package fuchsia;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;

public class SplittingWorkflowImpl implements SplittingWorkflow {

    private static final Logger log = Workflow.getLogger(SplittingWorkflowImpl.class);

    private final SplittingActivities activities = Workflow.newActivityStub(
            SplittingActivities.class,
            ActivityOptions.newBuilder()
                    .setStartToCloseTimeout(Duration.ofMinutes(5))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(5))
                            .setBackoffCoefficient(2.0)
                            .setMaximumInterval(Duration.ofMinutes(1))
                            .setMaximumAttempts(5)
                            .build())
                    .build());

    @Override
    public void split(int pollingInterval, int batchSize, int loopsBeforeReset) {
        for (int i = 0; i < loopsBeforeReset; i++) {
            try {
                List<String> claimed = activities.claimUnscannedDocuments(batchSize);

                for (String id : claimed) {
                    try {
                        activities.splitDocument(id);
                    } catch (ActivityFailure e) {
                        log.warn("Document {} could not be split after retries; it stays scanned with no entries. "
                                + "Delete it and re-upload once the ruleset is fixed.", id);
                    }
                }
            } catch (ActivityFailure e) {
                log.warn("Could not retrieve claim list. Will retry during next poll.");
            }
            Workflow.sleep(Duration.ofSeconds(pollingInterval));
        }
        Workflow.continueAsNew(pollingInterval, batchSize, loopsBeforeReset);
    }
}