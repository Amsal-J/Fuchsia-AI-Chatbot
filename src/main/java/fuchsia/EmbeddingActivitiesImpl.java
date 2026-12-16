package fuchsia;

import java.util.List;
import javax.sql.DataSource;

public class EmbeddingActivitiesImpl implements EmbeddingActivities {

    private final DataSource dataSource;
    private final EmbeddingClient client;   // passed in, so tests can hand it a fake

    public EmbeddingActivitiesImpl(DataSource dataSource, EmbeddingClient client) {
        this.dataSource = dataSource;
        this.client = client;
    }

    @Override
    public List<String> findUnembeddedEntries(int batchSize) {
        throw new UnsupportedOperationException("Not built yet (Stage 2)");
    }

    @Override
    public int embedEntries(List<String> entryIds) {
        throw new UnsupportedOperationException("Not built yet (Stage 2)");
    }
}