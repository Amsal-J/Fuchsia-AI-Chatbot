package fuchsia;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;

public class EmbeddingWorkflowImpl implements EmbeddingWorkflow {

    private static final Logger log = Workflow.getLogger(EmbeddingWorkflowImpl.class);

    private final EmbeddingActivities activities = Workflow.newActivityStub(
            EmbeddingActivities.class,
            ActivityOptions.newBuilder()
                    .setStartToCloseTimeout(Duration.ofMinutes(2))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(10))
                            .setBackoffCoefficient(2.0)
                            .setMaximumInterval(Duration.ofMinutes(2))
                            .setMaximumAttempts(5)
                            .build())
                    .build());

    @Override
    public void embed(int pollingInterval, int batchSize, int loopsBeforeReset) {
        for (int i = 0; i < loopsBeforeReset; i++) {
            try {
                List<String> found = activities.findUnembeddedEntries(batchSize);

                try {
                    if (!found.isEmpty()) {
                        activities.embedEntries(found);
                    }
                } catch (ActivityFailure e) {
                    log.warn("Batch of {} entr(ies) could not be embedded after retries: {}. They stay approved but unembedded; "
                            + "the next poll will find them again.", found.size(), found);
                }
            } catch (ActivityFailure e) {
                log.warn("Could not look up entries to embed. Will retry next poll.");
            }
            Workflow.sleep(Duration.ofSeconds(pollingInterval));
        }
        Workflow.continueAsNew(pollingInterval, batchSize, loopsBeforeReset);
    }
}