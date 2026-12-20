package fuchsia;

import io.temporal.client.WorkflowClient;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import javax.sql.DataSource;

public class EmbeddingWorker {
    public static void main(String[] args) {
        DataSource dataSource = Database.fromEnvironment();
        Database.migrate(dataSource);
        
        WorkflowServiceStubs service = Shared.connect();
        WorkflowClient client = WorkflowClient.newInstance(service);
        WorkerFactory factory = WorkerFactory.newInstance(client);

        Worker worker = factory.newWorker(Shared.EMBEDDING_TASK_QUEUE);

        worker.registerWorkflowImplementationTypes(EmbeddingWorkflowImpl.class);
        worker.registerActivitiesImplementations(new EmbeddingActivitiesImpl(dataSource, OpenAiEmbeddingClient.fromEnvironment()));

        factory.start();
        System.out.println("Embedding worker started. Polling task queue: " + Shared.EMBEDDING_TASK_QUEUE);
    }
}