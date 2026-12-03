package fuchsia;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;

public class IngestionWorkflowImpl implements IngestionWorkflow {

    private static final Logger log = Workflow.getLogger(IngestionWorkflowImpl.class);

    private final IngestionActivities activities = Workflow.newActivityStub(
        IngestionActivities.class,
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
    public void sync(String sourceDir, int pollingInterval, int loopsBeforeReset) {
        for (int i = 0; i < loopsBeforeReset; i++) {
            try {
                List<String> newFiles = activities.findNewFiles(sourceDir);

                for (String fileName : newFiles) {
                    try {
                        activities.storeFile(sourceDir, fileName);
                    } catch (ActivityFailure e) {
                        log.warn("Could not store {} after retries; will try again next poll", fileName);
                    }
                }
            } catch (ActivityFailure e) {
                log.warn("Could not scan {} after retries; will try again next poll", sourceDir);
            }
            Workflow.sleep(Duration.ofSeconds(pollingInterval));
        }
        Workflow.continueAsNew(sourceDir, pollingInterval, loopsBeforeReset);
    }
}
