package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.activity.Activity;
import io.temporal.activity.ActivityInfo;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EmbeddingWorkflowImplTest {

    private static final String TASK_QUEUE = "test-embedding-queue";

    private TestWorkflowEnvironment testEnv;
    private WorkflowClient client;
    private FakeActivities fake;

    // ---------- fake activities (behave like qa_entries + qa_embeddings) ----------

    public static class FakeActivities implements EmbeddingActivities {
        // Controls (set by each test)
        final List<String> approved = new CopyOnWriteArrayList<>();      // oldest first
        final AtomicInteger findFailuresRemaining = new AtomicInteger(0);
        final AtomicInteger embedFailuresRemaining = new AtomicInteger(0); // retryable, like a rate limit
        final Set<String> badResponseFor = ConcurrentHashMap.newKeySet(); // non-retryable for any batch holding one

        // Recordings (checked by each test)
        final Set<String> findIds = ConcurrentHashMap.newKeySet();       // one per poll, even if retried
        final List<Integer> findLimits = new CopyOnWriteArrayList<>();
        final List<List<String>> embedCalls = new CopyOnWriteArrayList<>(); // every attempt, retries included
        final Set<String> embedded = ConcurrentHashMap.newKeySet();

        @Override
        public synchronized List<String> findUnembeddedEntries(int batchSize) {
            ActivityInfo info = Activity.getExecutionContext().getInfo();
            findIds.add(info.getRunId() + ":" + info.getActivityId());
            findLimits.add(batchSize);

            if (findFailuresRemaining.getAndDecrement() > 0) {
                throw new RuntimeException("simulated find failure");
            }
            // Read-only, like NOT EXISTS: whatever isn't embedded yet comes back again
            return approved.stream().filter(id -> !embedded.contains(id)).limit(batchSize).toList();
        }

        @Override
        public int embedEntries(List<String> entryIds) {
            embedCalls.add(List.copyOf(entryIds));
            if (entryIds.stream().anyMatch(badResponseFor::contains)) {
                throw ApplicationFailure.newNonRetryableFailure("broken response", "BadEmbeddingResponse");
            }
            if (embedFailuresRemaining.getAndDecrement() > 0) {
                throw new RuntimeException("simulated rate limit");
            }
            embedded.addAll(entryIds);
            return entryIds.size();
        }
    }

    // ---------- setup / teardown ----------

    @BeforeEach
    void setUp() {
        testEnv = TestWorkflowEnvironment.newInstance();
        Worker worker = testEnv.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(EmbeddingWorkflowImpl.class);

        fake = new FakeActivities();
        worker.registerActivitiesImplementations(fake);

        testEnv.start();
        client = testEnv.getWorkflowClient();
    }

    @AfterEach
    void tearDown() {
        testEnv.close();
    }

    // ---------- helpers ----------

    private void startWorkflow(int pollSeconds, int batchSize, int loopsBeforeReset) {
        EmbeddingWorkflow workflow = client.newWorkflowStub(
                EmbeddingWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setTaskQueue(TASK_QUEUE)
                        .setWorkflowId("test-fuchsia-embedder")
                        .build());

        WorkflowClient.start(workflow::embed, pollSeconds, batchSize, loopsBeforeReset);
    }

    private void sleepUntil(BooleanSupplier condition, Duration max) {
        Duration step = Duration.ofSeconds(10);
        for (Duration waited = Duration.ZERO; waited.compareTo(max) < 0; waited = waited.plus(step)) {
            if (condition.getAsBoolean()) {
                return;
            }
            testEnv.sleep(step);
        }
    }

    // ---------- tests ----------

    @Test
    void embedsEveryApprovedEntry_inOneBatchCall() {
        fake.approved.addAll(List.of("e-a", "e-b", "e-c"));

        startWorkflow(60, 10, 100);
        sleepUntil(() -> fake.embedded.size() == 3, Duration.ofSeconds(30));

        assertEquals(List.of(List.of("e-a", "e-b", "e-c")), fake.embedCalls, "one call for the whole batch");
    }

    @Test
    void neverCallsEmbed_whenNothingIsWaiting() {
        startWorkflow(60, 10, 100);
        testEnv.sleep(Duration.ofMinutes(3));

        assertTrue(fake.findIds.size() >= 3, "it still polls");
        assertTrue(fake.embedCalls.isEmpty(), "but never runs an empty embed");
    }

    @Test
    void takesAtMostTheBatchSize_perPoll() {
        for (int i = 0; i < 25; i++) {
            fake.approved.add(String.format("e-%02d", i));
        }

        startWorkflow(60, 10, 100);
        sleepUntil(() -> fake.embedded.size() >= 10, Duration.ofSeconds(30));

        assertEquals(10, fake.embedCalls.get(0).size(), "first poll takes only 10");
        assertTrue(fake.findLimits.stream().allMatch(limit -> limit == 10), "batch size passed through: " + fake.findLimits);

        sleepUntil(() -> fake.embedded.size() == 25, Duration.ofMinutes(5));
        assertEquals(25, fake.embedded.size(), "the rest are picked up on later polls");
        assertEquals(3, fake.embedCalls.size(), "10 + 10 + 5");
    }

    @Test
    void pollsAgainAfterEachInterval() {
        long start = testEnv.currentTimeMillis();
        startWorkflow(60, 10, 100);
        testEnv.sleep(Duration.ofSeconds(210));

        int polls = fake.findIds.size();
        long elapsedSeconds = (testEnv.currentTimeMillis() - start) / 1000;
        long expected = elapsedSeconds / 60 + 1;   // one at the start, then one per minute

        assertTrue(Math.abs(polls - expected) <= 1,
                "expected about " + expected + " polls for " + elapsedSeconds + "s, got " + polls);
    }

    @Test
    void retryableFailure_isRetriedWithinTheSamePoll() {
        fake.approved.add("e-a");
        fake.embedFailuresRemaining.set(2);   // e.g. rate limited twice, then fine

        startWorkflow(60, 10, 100);
        sleepUntil(() -> fake.embedded.contains("e-a"), Duration.ofSeconds(50));

        assertTrue(fake.embedded.contains("e-a"));
        assertEquals(3, fake.embedCalls.size(), "2 failures + 1 success");
        assertEquals(1, fake.findIds.size(), "all inside the first poll");
    }

    @Test
    void batchThatFailsEveryRetry_isFoundAgainOnTheNextPoll() {
        // Nothing gets flipped, so a failed batch heals itself: no re-upload needed
        fake.approved.add("e-a");
        fake.embedFailuresRemaining.set(5);   // the whole first poll fails (all 5 attempts)

        startWorkflow(60, 10, 100);
        sleepUntil(() -> fake.embedded.contains("e-a"), Duration.ofMinutes(10));

        assertTrue(fake.embedded.contains("e-a"), "embedded on a later poll");
        assertEquals(6, fake.embedCalls.size(), "5 failed attempts, then 1 success next poll");
    }

    @Test
    void badResponse_isTriedOncePerPoll_notRetried() {
        fake.approved.add("e-bad");
        fake.badResponseFor.add("e-bad");

        startWorkflow(60, 10, 100);
        testEnv.sleep(Duration.ofSeconds(30));
        assertEquals(1, fake.embedCalls.size(), "non-retryable: no retries inside the poll");

        testEnv.sleep(Duration.ofMinutes(2));
        int calls = fake.embedCalls.size();
        assertTrue(calls >= 2 && calls <= fake.findIds.size(),
                "still approved and unembedded, so each poll tries it once: " + calls + " calls, "
                        + fake.findIds.size() + " polls");
    }

    @Test
    void failedFind_doesNotKillTheWorkflow() {
        fake.approved.add("e-a");
        fake.findFailuresRemaining.set(5);   // the whole first find fails (all 5 attempts)

        startWorkflow(60, 10, 100);
        sleepUntil(() -> !fake.embedded.isEmpty(), Duration.ofMinutes(15));

        assertTrue(fake.embedded.contains("e-a"), "picked up on a later poll; polls: " + fake.findIds.size());
    }

    @Test
    void keepsPolling_afterContinueAsNew() {
        startWorkflow(60, 10, 2);                 // reset history every 2 loops
        testEnv.sleep(Duration.ofSeconds(330));   // 5.5 minutes

        assertTrue(fake.findIds.size() >= 5, "expected at least 5 polls but got " + fake.findIds.size());
    }
}