package fuchsia;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;

public class AnswerWorkflowImpl implements AnswerWorkflow {

    private static final Logger log = Workflow.getLogger(AnswerWorkflowImpl.class);

    /** Quick, because a customer is waiting: two activities at 25s each still fit in the starter's 1 minute. */
    private final AnswerActivities activities = Workflow.newActivityStub(
            AnswerActivities.class,
            ActivityOptions.newBuilder()
                    .setStartToCloseTimeout(Duration.ofSeconds(15))      // one try
                    .setScheduleToCloseTimeout(Duration.ofSeconds(25))   // all tries together
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(1))
                            .setBackoffCoefficient(2.0)
                            .setMaximumAttempts(3)
                            .build())
                    .build());

    @Override
    public AnswerReply answer(AnswerRequest request) {
        try {
            List<RetrievedPair> pairs = activities.findSimilarPairs(request.question());
            if (pairs.isEmpty()) {
                return AnswerReply.fallback();   // nothing close enough: the model is never asked
            }
            return activities.writeReply(request.question(), pairs);
        } catch (ActivityFailure e) {
            // Daily cap, bad key, timeout, database down...: the customer gets the support form, never an error
            log.warn("Could not answer a question, sending the support form instead: {}", String.valueOf(e.getCause()));
            return AnswerReply.fallback();
        }
    }
}