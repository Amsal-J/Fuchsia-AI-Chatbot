package fuchsia;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;

import java.util.List;

@ActivityInterface
public interface SplittingActivities {
    @ActivityMethod
    List<String> claimUnscannedDocuments(int batchSize);

    @ActivityMethod
    int splitDocument(String documentId);
}