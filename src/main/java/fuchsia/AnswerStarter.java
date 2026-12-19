package fuchsia;

import java.util.UUID;
import java.time.Duration;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;

/** Asks one question from the command line and prints the reply. */
public class AnswerStarter {
    public static void main(String[] args) {
        AnswerRequest request;
        try {
            request = AnswerRequest.of(String.join(" ", args));
        } catch (IllegalArgumentException e) {
            System.out.println(e.getMessage());
            System.exit(1);
            return;
        }

        WorkflowServiceStubs service = Shared.connect();
        WorkflowClient client = WorkflowClient.newInstance(service);

        WorkflowOptions options = WorkflowOptions.newBuilder()
                .setWorkflowId(Shared.ANSWER_WORKFLOW_ID_PREFIX + UUID.randomUUID())
                .setTaskQueue(Shared.ANSWER_TASK_QUEUE)
                .setWorkflowExecutionTimeout(Duration.ofMinutes(1))
                .build();

        AnswerWorkflow workflow = client.newWorkflowStub(AnswerWorkflow.class, options);
        try {
            AnswerReply reply = workflow.answer(request);
            System.out.println(reply.text());
        } catch (WorkflowFailedException e) {
            System.out.println(e.getCause());
            System.exit(1);
        }

        System.exit(0);
    }
}