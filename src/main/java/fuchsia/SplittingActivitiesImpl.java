package fuchsia;

import io.temporal.activity.Activity;
import io.temporal.failure.ApplicationFailure;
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

public class SplittingActivitiesImpl implements SplittingActivities {

    private static final Logger log = LoggerFactory.getLogger(SplittingActivitiesImpl.class);

    /**
     * Picks the oldest unscanned documents and flips them to scanned, all in one
     * statement.
     * - The inner SELECT finds up to ? unscanned ids, oldest first.
     * - FOR UPDATE SKIP LOCKED: if another claimer is mid-way through grabbing a
     * row, skip it
     * instead of waiting, so two claimers can never get the same document.
     * - RETURNING id hands back exactly the rows that were flipped.
     */
    private static final String CLAIM_SQL = "UPDATE documents SET scan_status = 'scanned' "
            + "WHERE id IN (SELECT id FROM documents WHERE scan_status = 'unscanned' "
            + "             ORDER BY uploaded_at LIMIT ? FOR UPDATE SKIP LOCKED) "
            + "RETURNING id";
    private static final String LOAD_SQL = "SELECT content FROM documents WHERE id = ?";
    private static final String STORE_PAIR_SQL = "INSERT INTO qa_entries "
            + "(document_id, question, answer, fingerprint) "
            + "SELECT ?, ?, ?, ? "
            + "WHERE NOT EXISTS (SELECT 1 FROM qa_embeddings WHERE fingerprint = ?) "
            + "ON CONFLICT (fingerprint) DO NOTHING";

    private final DataSource dataSource;
    private final QaParser parser;

    public SplittingActivitiesImpl(DataSource dataSource, QaParser parser) {
        this.dataSource = dataSource;
        this.parser = parser;
    }

    @Override
    public List<String> claimUnscannedDocuments(int batchSize) {
        List<String> claimed = new ArrayList<>();

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(CLAIM_SQL)) {
            statement.setInt(1, batchSize);

            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    claimed.add(results.getString("id"));
                }
            }
        } catch (SQLException e) {
            throw Activity.wrap(e);
        }
        log.info("Claimed {} document(s) for splitting: {}", claimed.size(), claimed);
        return claimed;
    }

    @Override
    public int splitDocument(String documentId) {
        UUID id = UUID.fromString(documentId);
        byte[] content;

        try (Connection connection = dataSource.getConnection()) {

            try (PreparedStatement split = connection.prepareStatement(LOAD_SQL)) {
                split.setObject(1, id);

                try (ResultSet results = split.executeQuery()) {
                    if (!results.next()) {
                        log.info("Document {} no longer exists (deleted after it was claimed); nothing to split", id);
                        return 0;
                    } else {
                        content = results.getBytes("content");
                    }
                }
            }

            List<QaPair> pairs;
            try {
                pairs = parser.parse(content);
            } catch (IllegalArgumentException e) {
                throw ApplicationFailure.newNonRetryableFailure("Cannot parse document id: "
                        + id + ". Error Message: " + e.getMessage(), "UnparseableDocument");
            }

            connection.setAutoCommit(false);
            try (PreparedStatement insert = connection.prepareStatement(STORE_PAIR_SQL)) {
                int stored = 0;
                for (QaPair pair : pairs) {
                    insert.setObject(1, id);
                    insert.setString(2, pair.question());
                    insert.setString(3, pair.answer());
                    insert.setString(4, pair.fingerprint());
                    insert.setString(5, pair.fingerprint());
                    stored += insert.executeUpdate();
                }
                connection.commit();
                log.info("{} new pair(s) stored, {} duplicate(s) skipped for id {}, already stored or embedded.", stored, pairs.size() - stored, id);
                return stored;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw Activity.wrap(e);
        }
    }
}