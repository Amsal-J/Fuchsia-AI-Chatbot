package fuchsia;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/** Answers one customer question, then ends. Unlike the other three workflows, it returns something and never polls. */
@WorkflowInterface
public interface AnswerWorkflow {

    @WorkflowMethod
    AnswerReply answer(AnswerRequest request);
}