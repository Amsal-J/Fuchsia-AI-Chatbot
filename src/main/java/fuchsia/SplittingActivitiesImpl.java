package fuchsia;

import java.util.List;
import javax.sql.DataSource;

public class SplittingActivitiesImpl implements SplittingActivities {

    private final DataSource dataSource;
    private final QaParser parser;   // passed in, so tests can hand it a fake parser

    public SplittingActivitiesImpl(DataSource dataSource, QaParser parser) {
        this.dataSource = dataSource;
        this.parser = parser;
    }

    @Override
    public List<String> claimUnscannedDocuments(int batchSize) {
        throw new UnsupportedOperationException("Not built yet (Stage 2)");
    }

    @Override
    public int splitDocument(String documentId) {
        throw new UnsupportedOperationException("Not built yet (Stage 2)");
    }
}