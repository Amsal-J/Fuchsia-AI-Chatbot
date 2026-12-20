package fuchsia;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;

public class SplittingStarter {
    public static void main(String[] args) {
        WorkflowServiceStubs service = Shared.connect();
        WorkflowClient client = WorkflowClient.newInstance(service);

        WorkflowOptions options = WorkflowOptions.newBuilder()
                .setWorkflowId(Shared.SPLITTING_WORKFLOW_ID)
                .setTaskQueue(Shared.SPLITTING_TASK_QUEUE)
                .build();

        SplittingWorkflow workflow = client.newWorkflowStub(SplittingWorkflow.class, options);

        try {
            WorkflowExecution execution = WorkflowClient.start(
                    workflow::split,
                    Shared.POLLING_INTERVAL, Shared.SPLITTING_BATCH_SIZE, Shared.LOOPS_BEFORE_RESET);

            System.out.printf("Started splitting workflow. WorkflowId=%s RunId=%s%n",
                    execution.getWorkflowId(), execution.getRunId());
        } catch (WorkflowExecutionAlreadyStarted e) {
            System.out.println("Splitting workflow is already running (WorkflowId=" + Shared.SPLITTING_WORKFLOW_ID
                    + "). Nothing to do.");
        }

        System.exit(0);
    }
}