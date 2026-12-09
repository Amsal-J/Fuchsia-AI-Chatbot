package fuchsia;

import io.temporal.client.WorkflowClient;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import javax.sql.DataSource;

public class SplittingWorker {
    public static void main(String[] args) {
        DataSource dataSource = Database.fromEnvironment();
        Database.migrate(dataSource);

        WorkflowServiceStubs service = Shared.connect();
        WorkflowClient client = WorkflowClient.newInstance(service);
        WorkerFactory factory = WorkerFactory.newInstance(client);

        Worker worker = factory.newWorker(Shared.SPLITTING_TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(SplittingWorkflowImpl.class);
        worker.registerActivitiesImplementations(new SplittingActivitiesImpl(dataSource, new EmailQaParser()));

        factory.start();
        System.out.println("Splitting worker started. Polling task queue: " + Shared.SPLITTING_TASK_QUEUE);
    }
}