package fuchsia;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

@WorkflowInterface
public interface EmbeddingWorkflow {
    // TODO: one @WorkflowMethod "embed" with the same three parameters as SplittingWorkflow.split
    @WorkflowMethod 
    void embed(int pollingInterval, int batchSize, int loopsBeforeReset);
}