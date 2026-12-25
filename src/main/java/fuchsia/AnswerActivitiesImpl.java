package fuchsia;

import com.pgvector.PGvector;
import io.temporal.activity.Activity;
import io.temporal.failure.ApplicationFailure;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AnswerActivitiesImpl implements AnswerActivities {

    private final DataSource dataSource;
    private final EmbeddingClient embeddingClient;
    private final GenerationClient generationClient;

    public AnswerActivitiesImpl(DataSource dataSource, EmbeddingClient embeddingClient,
            GenerationClient generationClient) {
        this.dataSource = dataSource;
        this.embeddingClient = embeddingClient;
        this.generationClient = generationClient;
    }

    private static final Logger log = LoggerFactory.getLogger(AnswerActivitiesImpl.class); 


    /** Closest pairs first. <=> is cosine distance (0 = same meaning), so 1 - distance is the similarity. */
    private static final String SEARCH_SQL = "SELECT question, answer, 1 - (embedding <=> ?) "
                                            + "AS similarity FROM qa_embeddings WHERE model = ? "
                                            + "ORDER BY similarity DESC LIMIT ?";

    private static final String USAGE_LAST_DAY_SQL = "SELECT COALESCE(sum(tokens), 0) FROM answer_usage "
                                                    + "WHERE created_at > now() - interval '24 hours'";

    private static final String RECORD_USAGE_SQL = "INSERT INTO answer_usage (tokens, model) "
                                                    + "VALUES (?, ?)";

    @Override
    public List<RetrievedPair> findSimilarPairs(String question) {
        // ---------- 1. embed the question ----------
        checkDailyCap();
        EmbeddingResult result;

        try {
            result = embeddingClient.embedQuestion(question);
        } catch (AiProviderException e) {
            throw toFailure(e);
        }

        recordUsage(result.tokensUsed(), embeddingClient.model());

        List<float[]> vectors = result.vectors();
        if (vectors.size() != 1 || vectors.get(0).length != Shared.EMBEDDING_DIMENSIONS) {
            throw ApplicationFailure.newNonRetryableFailure(
                "Expected 1 vector of " + Shared.EMBEDDING_DIMENSIONS + " numbers for the question",
                "BadEmbeddingResponse");
        }

        float[] vector = vectors.get(0);

        // ---------- 2. search ----------
        List<RetrievedPair> kept = new ArrayList<>();
        List<Double> scores = new ArrayList<>();

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(SEARCH_SQL)) {
            statement.setObject(1, new PGvector(vector));
            statement.setString(2, embeddingClient.model());
            statement.setInt(3, Shared.RETRIEVAL_LIMIT);

            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    double similarity = results.getDouble("similarity");
                    scores.add(similarity);
                    if (similarity >= Shared.MIN_SIMILARITY) {
                        kept.add(new RetrievedPair(
                            results.getString("question"),
                            results.getString("answer"),
                            similarity));
                    }
                }
            }
        } catch (SQLException e) {
            throw Activity.wrap(e);
        }

        log.info("Similarity scores {}: kept {} at or above {}", scores, kept.size(), Shared.MIN_SIMILARITY);
        return kept;
    }

    @Override
    public AnswerReply writeReply(String question, List<RetrievedPair> pairs) {
        if (pairs.isEmpty()) {
            return AnswerReply.fallback();
        }

        checkDailyCap();

        GenerationResult result;
        try {
            result = generationClient.generate(AnswerPrompt.instructions(), AnswerPrompt.build(question, pairs));
        } catch (AiProviderException e) {
            throw toFailure(e);
        }

        recordUsage(result.tokensUsed(), generationClient.model());

        String text = result.text();
        if (text == null || text.isBlank()) {
            log.info("Model gave an empty reply (cut off or blocked): sending the support form");
            return AnswerReply.fallback();
        }
        if (text.contains(AnswerPrompt.NO_ANSWER)) {
            log.info("Model said the pairs don't cover the question: sending the support form");
            return AnswerReply.fallback();
        }
        log.info("Model answered: {} characters, {} tokens", text.strip().length(), result.tokensUsed());
        return new AnswerReply(true, text.strip());
    }

    // ---------- helpers ----------

    /** Checks the token used against the alloted daily token cap, and if the amount is exceeded,
     * a non-retryable ActivityFailure is thrown with the type DailyTokenCapReached. */
    private void checkDailyCap() {
        long used;
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(USAGE_LAST_DAY_SQL);
                ResultSet results = statement.executeQuery()) {
            results.next();
            used = results.getLong(1);
        } catch (SQLException e) {
            throw Activity.wrap(e);
        }
        if (used >= Shared.ANSWER_TOKENS_PER_DAY) {
            throw ApplicationFailure.newNonRetryableFailure("Daily token cap reached: " + used + " of "
                    + Shared.ANSWER_TOKENS_PER_DAY + " tokens used in the last 24 hours", "DailyTokenCapReached");
        }
    }

    /** Entries to the answer_usage table for token usage from retrieval processes */
    private void recordUsage(long tokens, String model) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(RECORD_USAGE_SQL)) {
            statement.setLong(1, tokens);
            statement.setString(2, model);
            statement.executeUpdate();
        } catch (SQLException e) {
            log.error("Could not record usage of {} tokens; the daily cap will undercount it",
                    tokens, e);
        }
    }

    /** catches retryable errors and throws e back, otherwise throws a
     * non-retryable ActivityFailure exception with the message and type */
    private static RuntimeException toFailure(AiProviderException e) {
        if (e.retryable()) {
            return e;
        } else {
            return ApplicationFailure.newNonRetryableFailure(e.getMessage(), e.type());
        }
    }
}