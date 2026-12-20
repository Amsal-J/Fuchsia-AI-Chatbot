package fuchsia;

import io.temporal.failure.ApplicationFailure;

public class AnswerWorkflowImpl implements AnswerWorkflow {

    @Override
    public AnswerReply answer(AnswerRequest request) {
        // Not UnsupportedOperationException: inside a workflow, Temporal would keep retrying that,
        // and this time something is waiting for the result.
        throw ApplicationFailure.newNonRetryableFailure("Not built yet (Stage 2)", "NotBuiltYet");
    }
}