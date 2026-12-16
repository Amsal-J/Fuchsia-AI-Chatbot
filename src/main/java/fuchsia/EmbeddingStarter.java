package fuchsia;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;

public class EmbeddingStarter {
    public static void main(String[] args) {
        WorkflowServiceStubs service = Shared.connect();
        WorkflowClient client = WorkflowClient.newInstance(service);

        WorkflowOptions options = WorkflowOptions.newBuilder()
                .setWorkflowId(Shared.EMBEDDING_WORKFLOW_ID)
                .setTaskQueue(Shared.EMBEDDING_TASK_QUEUE)
                .build();

        EmbeddingWorkflow workflow = client.newWorkflowStub(EmbeddingWorkflow.class, options);

        try {
            WorkflowExecution execution = WorkflowClient.start(
                    workflow::embed,
                    Shared.POLLING_INTERVAL, Shared.EMBEDDING_BATCH_SIZE, Shared.LOOPS_BEFORE_RESET);

            System.out.printf("Started embedding workflow. WorkflowId=%s RunId=%s%n",
                    execution.getWorkflowId(), execution.getRunId());
        } catch (WorkflowExecutionAlreadyStarted e) {
            System.out.println("Embedding workflow is already running (WorkflowId=" + Shared.EMBEDDING_WORKFLOW_ID
                    + "). Nothing to do.");
        }

        System.exit(0);
    }
}