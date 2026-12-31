package fuchsia;

import com.pgvector.PGvector;
import io.temporal.activity.Activity;
import io.temporal.failure.ApplicationFailure;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class EmbeddingActivitiesImpl implements EmbeddingActivities {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingActivitiesImpl.class);

    /**
     * Approved entries whose fingerprint has no embedding yet, oldest first.
     * Read-only: nothing is flipped. Once a row lands in qa_embeddings, NOT EXISTS stops returning it.
     */
    private static final String FIND_SQL = "SELECT id FROM qa_entries "
            + "WHERE process_status = 'processed' "
            + "AND NOT EXISTS (SELECT 1 FROM qa_embeddings WHERE "
            + "qa_embeddings.fingerprint = qa_entries.fingerprint) "
            + "ORDER BY created_at LIMIT ?";

    /** The entries' text. "id = ANY(?)" matches every id in one array parameter: one query, not ten. */
    private static final String LOAD_SQL = "SELECT question, answer, fingerprint FROM qa_entries WHERE id = ANY(?)";

    /**
     * Stores the vector only if its entry still exists: it may have been deleted while the provider was working.
     * FOR SHARE waits for a delete that's in progress, so a deleted pair can't come back.
     */
    private static final String STORE_SQL = "INSERT INTO qa_embeddings "
            + "(fingerprint, question, answer, embedding, model) "
            + "SELECT ?, ?, ?, ?, ? FROM qa_entries WHERE fingerprint = ? FOR SHARE "
            + "ON CONFLICT (fingerprint) DO NOTHING";

    /** Tokens spent in the last 24 hours (a rolling window, so no time-zone questions). */
    private static final String USAGE_LAST_DAY_SQL = "SELECT COALESCE(sum(tokens), 0) FROM embedding_usage "
            + "WHERE created_at > now() - interval '24 hours'";

    private static final String RECORD_USAGE_SQL = "INSERT INTO embedding_usage (tokens, entries, model) "
            + "VALUES (?, ?, ?)";

    /** One loaded entry. Keeps the STORED fingerprint next to its pair (see embedEntries). */
    private record Entry(String fingerprint, QaPair pair) {}

    private final DataSource dataSource;
    private final EmbeddingClient client;

    public EmbeddingActivitiesImpl(DataSource dataSource, EmbeddingClient client) {
        this.dataSource = dataSource;
        this.client = client;
    }

    @Override
    public List<String> findUnembeddedEntries(int batchSize) {
        List<String> found = new ArrayList<>();

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(FIND_SQL)) {
            statement.setInt(1, batchSize);

            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    found.add(results.getString("id"));
                }
            }
        } catch (SQLException e) {
            throw Activity.wrap(e);
        }
        if (!found.isEmpty()) {
            log.info("Found {} entries for embedding: {}", found.size(), found);
        }
        return found;
    }

    @Override
    public int embedEntries(List<String> entryIds) {
        // ---------- 1. load ----------
        UUID[] uuids = new UUID[entryIds.size()];
        for (int i = 0; i < entryIds.size(); i++) {
            uuids[i] = UUID.fromString(entryIds.get(i));
        }

        List<Entry> entries = new ArrayList<>();

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(LOAD_SQL)) {
            Array ids = connection.createArrayOf("uuid", uuids);
            statement.setArray(1, ids);

            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    entries.add(new Entry(results.getString("fingerprint"),
                        new QaPair(results.getString("question"), results.getString("answer"))));
                }
            }
        } catch (SQLException e) {
            throw Activity.wrap(e);
        }

        if (entries.isEmpty()) {
            log.info("None of the {} entr(ies) still exist (rejected/deleted since they were found): {}", entryIds.size(), entryIds);
            return 0;
        }

        // ---------- 2. embed ----------
        List<String> texts = new ArrayList<>();
        for (Entry entry:entries) {
            texts.add(entry.pair().embeddingText());
        }

        // Daily cap: checked BEFORE the call, so going over it never costs anything
        long spent = tokensUsedInLastDay();
        if (spent >= Shared.EMBEDDING_TOKENS_PER_DAY) {
            throw ApplicationFailure.newNonRetryableFailure("Daily token cap reached: " + spent + " of "
                    + Shared.EMBEDDING_TOKENS_PER_DAY + " tokens used in the last 24 hours. "
                    + "Embedding resumes on its own as older usage passes 24 hours.", "DailyTokenCapReached");
        }

        EmbeddingResult result;
        try {
            result = client.embed(texts);
        } catch (AiProviderException e) {
            if (e.retryable()) {
                throw e;   // rate limit, provider down, network: Temporal retries with backoff
            }
            // wrong key, quota used up, bad request, broken response: retrying can't fix it
            throw ApplicationFailure.newNonRetryableFailure(e.getMessage(), e.type());
        }
        // Recorded straight away: the usage counts once the provider answers, even if a check or the store fails
        recordUsage(result.tokensUsed(), entries.size());
        List<float[]> vectors = result.vectors();

        if (texts.size() != vectors.size()) {
            throw ApplicationFailure.newNonRetryableFailure("Vector to texts size mismatch. " 
            + "Sent " + texts.size() + " texts, got " + vectors.size() + " vectors", "BadEmbeddingResponse");
        }
        for (float[] vector:vectors) {
            if (vector.length != Shared.EMBEDDING_DIMENSIONS) {
                throw ApplicationFailure.newNonRetryableFailure("Vector size did not match EMBEDDING_DIMENSIONS variable. "
                + "Vector length: " + vector.length + ", Expected length: " + Shared.EMBEDDING_DIMENSIONS + ".", "BadEmbeddingSizes");
            }
        }

        // ---------- 3. store ----------
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(STORE_SQL)) {
                int count = 0;
                for (int i = 0; i < entries.size(); i++) {
                    Entry entry = entries.get(i);
                    statement.setString(1, entry.fingerprint());
                    statement.setString(2, entry.pair().question());
                    statement.setString(3, entry.pair().answer());
                    statement.setObject(4, new PGvector(vectors.get(i)));
                    statement.setString(5, client.model());
                    statement.setString(6, entry.fingerprint());
                    count += statement.executeUpdate();
                }
                connection.commit();
                log.info("{} new embedding(s) stored, {} skipped (already embedded or deleted meanwhile).", count, entries.size() - count);
                return count;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw Activity.wrap(e);
        }
    }

    /** Sum of embedding_usage.tokens over the last 24 hours. */
    private long tokensUsedInLastDay() {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(USAGE_LAST_DAY_SQL);
                ResultSet results = statement.executeQuery()) {
            results.next();   // sum(...) always returns exactly one row
            return results.getLong(1);
        } catch (SQLException e) {
            throw Activity.wrap(e);
        }
    }

    /**
     * One row per successful provider call. If this insert fails, it's logged and the batch carries on:
     * throwing would make Temporal retry the activity and call the provider a second time over bookkeeping.
     */
    private void recordUsage(long tokens, int entryCount) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(RECORD_USAGE_SQL)) {
            statement.setLong(1, tokens);
            statement.setInt(2, entryCount);
            statement.setString(3, client.model());
            statement.executeUpdate();
        } catch (SQLException e) {
            log.error("Could not record usage of {} tokens for {} entr(ies); the daily cap will undercount it",
                    tokens, entryCount, e);
        }
    }
}