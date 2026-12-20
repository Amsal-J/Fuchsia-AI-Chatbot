package fuchsia;

import java.util.List;
import javax.sql.DataSource;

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

    @Override
    public List<RetrievedPair> findSimilarPairs(String question) {
        throw new UnsupportedOperationException("Not built yet (Stage 2)");
    }

    @Override
    public AnswerReply writeReply(String question, List<RetrievedPair> pairs) {
        throw new UnsupportedOperationException("Not built yet (Stage 2)");
    }
}