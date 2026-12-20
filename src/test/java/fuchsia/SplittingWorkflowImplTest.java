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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SplittingWorkflowImplTest {

    private static final String TASK_QUEUE = "test-splitting-queue";

    private TestWorkflowEnvironment testEnv;
    private WorkflowClient client;
    private FakeActivities fake;

    // ---------- fake activities (behave like the documents table) ----------

    public static class FakeActivities implements SplittingActivities {
        // Controls (set by each test)
        final List<String> unscanned = new CopyOnWriteArrayList<>();   // claimed in this order
        final AtomicInteger claimFailuresRemaining = new AtomicInteger(0);
        final Set<String> failToSplit = ConcurrentHashMap.newKeySet();   // retryable failure
        final Set<String> unparseable = ConcurrentHashMap.newKeySet();   // non-retryable failure

        // Recordings (checked by each test)
        final Set<String> claimIds = ConcurrentHashMap.newKeySet();   // one per poll, even if retried
        final List<Integer> claimLimits = new CopyOnWriteArrayList<>();
        final List<String> splitAttempts = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<String> split = new CopyOnWriteArrayList<>();

        @Override
        public synchronized List<String> claimUnscannedDocuments(int limit) {
            ActivityInfo info = Activity.getExecutionContext().getInfo();
            claimIds.add(info.getRunId() + ":" + info.getActivityId());
            claimLimits.add(limit);

            if (claimFailuresRemaining.getAndDecrement() > 0) {
                throw new RuntimeException("simulated claim failure");
            }
            List<String> batch = new ArrayList<>(unscanned.subList(0, Math.min(limit, unscanned.size())));
            unscanned.removeAll(batch);   // claimed = scanned, never handed out again
            return batch;
        }

        @Override
        public int splitDocument(String documentId) {
            splitAttempts.add(documentId);
            if (unparseable.contains(documentId)) {
                throw ApplicationFailure.newNonRetryableFailure("not an email: " + documentId, "UnparseableDocument");
            }
            if (failToSplit.contains(documentId)) {
                throw new RuntimeException("simulated split failure: " + documentId);
            }
            split.addIfAbsent(documentId);
            return 1;
        }
    }

    // ---------- setup / teardown ----------

    @BeforeEach
    void setUp() {
        testEnv = TestWorkflowEnvironment.newInstance();
        Worker worker = testEnv.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(SplittingWorkflowImpl.class);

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
        SplittingWorkflow workflow = client.newWorkflowStub(
                SplittingWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setTaskQueue(TASK_QUEUE)
                        .setWorkflowId("test-fuchsia-splitter")
                        .build());

        WorkflowClient.start(workflow::split, pollSeconds, batchSize, loopsBeforeReset);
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
    void splitsEveryClaimedDocument() {
        fake.unscanned.addAll(List.of("doc-a", "doc-b", "doc-c"));

        startWorkflow(60, 10, 100);
        sleepUntil(() -> fake.split.size() == 3, Duration.ofSeconds(30));

        assertEquals(List.of("doc-a", "doc-b", "doc-c"), fake.split);
    }

    @Test
    void doesNotSplitAnything_whenNothingIsUnscanned() {
        startWorkflow(60, 10, 100);
        testEnv.sleep(Duration.ofMinutes(3));

        assertTrue(fake.splitAttempts.isEmpty());
    }

    @Test
    void claimsAtMostTheBatchSize_perPoll() {
        for (int i = 0; i < 25; i++) {
            fake.unscanned.add(String.format("doc-%02d", i));
        }

        startWorkflow(60, 10, 100);
        sleepUntil(() -> fake.split.size() >= 10, Duration.ofSeconds(30));

        assertEquals(10, fake.split.size(), "first poll takes only 10");
        assertTrue(fake.claimLimits.stream().allMatch(limit -> limit == 10), "batch size passed through: " + fake.claimLimits);

        sleepUntil(() -> fake.split.size() == 25, Duration.ofMinutes(5));
        assertEquals(25, fake.split.size(), "the rest are picked up on later polls");
    }

    @Test
    void claimsAgainAfterEachPollInterval() {
        long start = testEnv.currentTimeMillis();
        startWorkflow(60, 10, 100);
        testEnv.sleep(Duration.ofSeconds(210));

        int polls = fake.claimIds.size();
        long elapsedSeconds = (testEnv.currentTimeMillis() - start) / 1000;
        long expected = elapsedSeconds / 60 + 1;   // one at the start, then one per minute

        assertTrue(Math.abs(polls - expected) <= 1,
                "expected about " + expected + " polls for " + elapsedSeconds + "s, got " + polls);
    }

    @Test
    void oneFailingDocument_doesNotStopTheOthers() {
        fake.unscanned.addAll(List.of("doc-a", "doc-bad", "doc-c"));
        fake.failToSplit.add("doc-bad");

        startWorkflow(60, 10, 100);
        sleepUntil(() -> fake.split.size() == 2, Duration.ofMinutes(3));

        assertEquals(List.of("doc-a", "doc-c"), fake.split);
        assertEquals(5, Collections.frequency(fake.splitAttempts, "doc-bad"), "retried up to MaximumAttempts");
    }

    @Test
    void failedDocument_isNotTriedAgainOnLaterPolls() {
        // It was claimed (scanned) once, so later polls never hand it out again
        fake.unscanned.add("doc-bad");
        fake.failToSplit.add("doc-bad");

        startWorkflow(60, 10, 100);
        testEnv.sleep(Duration.ofMinutes(6));

        assertEquals(5, Collections.frequency(fake.splitAttempts, "doc-bad"),
                "5 attempts in the first poll, then never again");
    }

    @Test
    void unparseableDocument_isTriedExactlyOnce() {
        fake.unscanned.addAll(List.of("photo-png", "doc-ok"));
        fake.unparseable.add("photo-png");

        startWorkflow(60, 10, 100);
        sleepUntil(() -> fake.split.contains("doc-ok"), Duration.ofMinutes(2));
        testEnv.sleep(Duration.ofMinutes(2));

        assertEquals(1, Collections.frequency(fake.splitAttempts, "photo-png"), "non-retryable: no retries");
        assertEquals(List.of("doc-ok"), fake.split);
    }

    @Test
    void failedClaim_doesNotKillTheWorkflow() {
        fake.unscanned.add("doc-a");
        fake.claimFailuresRemaining.set(5);   // the whole first claim fails (all 5 attempts)

        startWorkflow(60, 10, 100);
        sleepUntil(() -> !fake.split.isEmpty(), Duration.ofMinutes(15));

        assertEquals(List.of("doc-a"), fake.split, "picked up on a later poll; polls: " + fake.claimIds.size());
    }

    @Test
    void keepsPolling_afterContinueAsNew() {
        startWorkflow(60, 10, 2);                 // reset history every 2 loops
        testEnv.sleep(Duration.ofSeconds(330));   // 5.5 minutes

        assertTrue(fake.claimIds.size() >= 5, "expected at least 5 polls but got " + fake.claimIds.size());
    }
}