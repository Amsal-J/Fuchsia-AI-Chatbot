package fuchsia;

import io.temporal.client.WorkflowClient;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import javax.sql.DataSource;

public class IngestionWorker {
    public static void main(String[] args) {
        DataSource dataSource = Database.fromEnvironment();
        Database.migrate(dataSource);

        WorkflowServiceStubs service = Shared.connect();
        WorkflowClient client = WorkflowClient.newInstance(service);
        WorkerFactory factory = WorkerFactory.newInstance(client);

        Worker worker = factory.newWorker(Shared.TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(IngestionWorkflowImpl.class);
        worker.registerActivitiesImplementations(new IngestionActivitiesImpl(dataSource));

        factory.start();
        System.out.println("Worker started. Polling task queue: " + Shared.TASK_QUEUE);
    }
}