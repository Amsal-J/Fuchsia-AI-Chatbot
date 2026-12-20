package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.client.WorkflowOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnswerWorkflowImplTest {

    private static final String TASK_QUEUE = "test-answer-queue";
    private static final String QUESTION = "do you ship to Canada?";
    private static final List<RetrievedPair> PAIRS =
            List.of(new RetrievedPair("Do you ship to Canada?", "Yes", 0.9));
    private static final AnswerReply REPLY = new AnswerReply(true, "Yes, we ship to Canada.");

    private TestWorkflowEnvironment testEnv;
    private FakeActivities fake;

    // ---------- fake activities ----------

    public static class FakeActivities implements AnswerActivities {
        // Controls (set by each test)
        volatile List<RetrievedPair> found = PAIRS;
        final AtomicInteger findFailuresRemaining = new AtomicInteger(0);    // retryable, like a rate limit
        final AtomicInteger writeFailuresRemaining = new AtomicInteger(0);
        volatile boolean capReached = false;                                 // non-retryable

        // Recordings (every attempt, retries included)
        final List<String> findCalls = new CopyOnWriteArrayList<>();
        final List<String> writeCalls = new CopyOnWriteArrayList<>();
        final List<List<RetrievedPair>> pairsSent = new CopyOnWriteArrayList<>();

        @Override
        public List<RetrievedPair> findSimilarPairs(String question) {
            findCalls.add(question);
            if (capReached) {
                throw ApplicationFailure.newNonRetryableFailure("cap reached", "DailyTokenCapReached");
            }
            if (findFailuresRemaining.getAndDecrement() > 0) {
                throw new RuntimeException("simulated rate limit");
            }
            return found;
        }

        @Override
        public AnswerReply writeReply(String question, List<RetrievedPair> pairs) {
            writeCalls.add(question);
            pairsSent.add(pairs);
            if (writeFailuresRemaining.getAndDecrement() > 0) {
                throw new RuntimeException("simulated provider outage");
            }
            return REPLY;
        }
    }

    // ---------- setup / teardown ----------

    @BeforeEach
    void setUp() {
        testEnv = TestWorkflowEnvironment.newInstance();
        Worker worker = testEnv.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(AnswerWorkflowImpl.class);
        fake = new FakeActivities();
        worker.registerActivitiesImplementations(fake);
        testEnv.start();
    }

    @AfterEach
    void tearDown() {
        testEnv.close();
    }

    /** Asks the way AnswerStarter does: a direct call that waits for the reply, with the same 1 minute limit. */
    private AnswerReply ask() {
        AnswerWorkflow workflow = testEnv.getWorkflowClient().newWorkflowStub(AnswerWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setTaskQueue(TASK_QUEUE)
                        .setWorkflowExecutionTimeout(Duration.ofMinutes(1))
                        .build());
        return workflow.answer(new AnswerRequest(QUESTION));
    }

    // ---------- tests ----------

    @Test
    void returnsTheReply_writtenFromThePairsThatWereFound() {
        assertEquals(REPLY, ask());

        assertEquals(List.of(QUESTION), fake.findCalls);
        assertEquals(List.of(QUESTION), fake.writeCalls);
        assertEquals(List.of(PAIRS), fake.pairsSent);
    }

    @Test
    void noCloseMatch_givesTheFallback_withoutAskingTheModel() {
        fake.found = List.of();

        assertEquals(AnswerReply.fallback(), ask());
        assertTrue(fake.writeCalls.isEmpty());
    }

    @Test
    void shortOutage_isRetried_andTheCustomerStillGetsAnAnswer() {
        fake.findFailuresRemaining.set(1);
        fake.writeFailuresRemaining.set(2);

        assertEquals(REPLY, ask());
        assertEquals(2, fake.findCalls.size(), "1 failure + 1 success");
        assertEquals(3, fake.writeCalls.size(), "2 failures + 1 success");
    }

    @Test
    void searchThatKeepsFailing_givesTheFallback_notAnError() {
        fake.findFailuresRemaining.set(100);

        assertEquals(AnswerReply.fallback(), ask());
        assertEquals(3, fake.findCalls.size(), "3 attempts, then it stops making the customer wait");
        assertTrue(fake.writeCalls.isEmpty());
    }

    @Test
    void writingThatKeepsFailing_givesTheFallback_notAnError() {
        fake.writeFailuresRemaining.set(100);

        assertEquals(AnswerReply.fallback(), ask());
        assertEquals(3, fake.writeCalls.size());
    }

    @Test
    void failureRetryingCantFix_givesTheFallbackStraightAway() {
        fake.capReached = true;

        assertEquals(AnswerReply.fallback(), ask());
        assertEquals(1, fake.findCalls.size(), "the cap won't clear in a few seconds, so no retries");
    }
}