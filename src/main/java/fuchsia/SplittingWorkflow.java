package fuchsia;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

@WorkflowInterface
public interface SplittingWorkflow {
    @WorkflowMethod
    void split(int pollingInterval, int batchSize, int loopsBeforeReset);
}