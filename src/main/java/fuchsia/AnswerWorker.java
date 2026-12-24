package fuchsia;

import io.temporal.client.WorkflowClient;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import javax.sql.DataSource;

public class AnswerWorker {
    public static void main(String[] args) {
        DataSource dataSource = Database.fromEnvironment();
        Database.migrate(dataSource);
        
        WorkflowServiceStubs service = Shared.connect();
        WorkflowClient client = WorkflowClient.newInstance(service);
        WorkerFactory factory = WorkerFactory.newInstance(client);

        Worker worker = factory.newWorker(Shared.ANSWER_TASK_QUEUE);

        worker.registerWorkflowImplementationTypes(AnswerWorkflowImpl.class);
        worker.registerActivitiesImplementations(new AnswerActivitiesImpl(
                dataSource, EmbeddingClients.fromConfig(), GenerationClients.fromConfig()));
        factory.start();
        System.out.println("Answering worker started. Polling task queue: " + Shared.ANSWER_TASK_QUEUE);
    }
}