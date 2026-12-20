package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.failure.ApplicationFailure;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Workflow 4's activities against a real PostgreSQL, with fake clients standing in for the AI provider. */
class AnswerActivitiesImplTest {

    private static final String QUESTION = "do you ship to Canada?";
    private static final List<RetrievedPair> PAIRS = List.of(
            new RetrievedPair("Do you ship to Canada?", "Yes, duties are calculated at checkout", 0.9),
            new RetrievedPair("How long is shipping?", "About 5 business days", 0.7));

    private final List<String> questionsEmbedded = new ArrayList<>();
    private List<float[]> vectorsReturned;
    private RuntimeException embeddingThrows;

    /** Each call to the text model, as [instructions, prompt]. */
    private final List<List<String>> generateCalls = new ArrayList<>();
    private String modelWrites = "Yes, we do!";
    private RuntimeException generationThrows;

    private AnswerActivitiesImpl activities;

    @BeforeEach
    void setUp() throws SQLException {
        TestDatabase.clear();
        vectorsReturned = List.of(vectorWithSimilarity(1.0));
        EmbeddingClient embeddingClient = new EmbeddingClient() {
            @Override
            public EmbeddingResult embed(List<String> texts) {
                throw new AssertionError("a customer's question must go through embedQuestion");
            }

            @Override
            public EmbeddingResult embedQuestion(String question) {
                questionsEmbedded.add(question);
                if (embeddingThrows != null) {
                    throw embeddingThrows;
                }
                return new EmbeddingResult(vectorsReturned, 8);
            }

            @Override
            public String model() {
                return "fake-embedder";
            }
        };
        GenerationClient generationClient = new GenerationClient() {
            @Override
            public GenerationResult generate(String instructions, String prompt) {
                generateCalls.add(List.of(instructions, prompt));
                if (generationThrows != null) {
                    throw generationThrows;
                }
                return new GenerationResult(modelWrites, 120);
            }

            @Override
            public String model() {
                return "fake-writer";
            }
        };
        activities = new AnswerActivitiesImpl(TestDatabase.dataSource(), embeddingClient, generationClient);
    }

    // -------------- helpers --------------

    /**
     * The fake question's vector points straight along the first axis. This one is tilted away from it
     * by just enough that the cosine similarity between the two is the number asked for.
     */
    private static float[] vectorWithSimilarity(double similarity) {
        float[] vector = new float[Shared.EMBEDDING_DIMENSIONS];
        vector[0] = (float) similarity;
        vector[1] = (float) Math.sqrt(1 - similarity * similarity);
        return vector;
    }

    /** A similarity above the cutoff: 0 = right at it, 1 = identical. Still valid after MIN_SIMILARITY is tuned. */
    private static double aboveCutoff(double howFar) {
        return Shared.MIN_SIMILARITY + (1 - Shared.MIN_SIMILARITY) * howFar;
    }

    private static void store(String question, double similarity, String model) throws SQLException {
        TestDatabase.update("INSERT INTO qa_embeddings (fingerprint, question, answer, embedding, model) "
                + "VALUES (?, ?, ?, ?::vector, ?)", question, question, "answer to " + question,
                Arrays.toString(vectorWithSimilarity(similarity)), model);
    }

    private static void store(String question, double similarity) throws SQLException {
        store(question, similarity, "fake-embedder");
    }

    private static List<String> questionsOf(List<RetrievedPair> pairs) {
        return pairs.stream().map(RetrievedPair::question).toList();
    }

    private static List<List<Object>> usage() throws SQLException {
        return TestDatabase.query("SELECT tokens, model FROM answer_usage");
    }

    private static void insertUsage(long tokens, String age) throws SQLException {
        TestDatabase.update("INSERT INTO answer_usage (tokens, model, created_at) "
                + "VALUES (?, 'm', now() - ?::interval)", tokens, age);
    }

    private static void assertFailsWithoutRetries(String type, Runnable call) {
        ApplicationFailure failure = assertThrows(ApplicationFailure.class, call::run);
        assertTrue(failure.isNonRetryable());
        assertEquals(type, failure.getType());
    }

    // -------------- findSimilarPairs --------------

    @Test
    void find_returnsTheClosestPairsFirst_withTheirSimilarity() throws SQLException {
        store("close", aboveCutoff(0.5));
        store("closest", aboveCutoff(0.9));

        List<RetrievedPair> found = activities.findSimilarPairs(QUESTION);

        assertEquals(List.of("closest", "close"), questionsOf(found));
        assertEquals("answer to closest", found.get(0).answer());
        assertEquals(aboveCutoff(0.9), found.get(0).similarity(), 0.001);
        assertEquals(List.of(QUESTION), questionsEmbedded);
    }

    @Test
    void find_dropsPairsBelowTheCutoff() throws SQLException {
        store("related", aboveCutoff(0.1));
        store("just under", Shared.MIN_SIMILARITY - 0.02);
        store("unrelated", 0.1);

        assertEquals(List.of("related"), questionsOf(activities.findSimilarPairs(QUESTION)));
    }

    @Test
    void find_returnsEmpty_whenNothingIsCloseOrNothingIsStored() throws SQLException {
        assertTrue(activities.findSimilarPairs(QUESTION).isEmpty(), "empty table");

        store("unrelated", 0.1);
        assertTrue(activities.findSimilarPairs(QUESTION).isEmpty(), "only a weak match");
    }

    @Test
    void find_returnsAtMostTheLimit_keepingTheBest() throws SQLException {
        for (int i = 1; i <= Shared.RETRIEVAL_LIMIT + 2; i++) {
            store("pair " + i, aboveCutoff(i / 10.0));   // a higher number is a closer match
        }

        List<String> found = questionsOf(activities.findSimilarPairs(QUESTION));

        assertEquals(Shared.RETRIEVAL_LIMIT, found.size());
        assertEquals("pair " + (Shared.RETRIEVAL_LIMIT + 2), found.get(0));
        assertFalse(found.contains("pair 1"), "the weakest two are the ones left out");
        assertFalse(found.contains("pair 2"), "the weakest two are the ones left out");
    }

    @Test
    void find_ignoresVectorsFromAnotherModel() throws SQLException {
        store("from the old model", aboveCutoff(0.9), "some-older-model");
        store("from this model", aboveCutoff(0.5));

        assertEquals(List.of("from this model"), questionsOf(activities.findSimilarPairs(QUESTION)));
    }

    @Test
    void find_recordsWhatEmbeddingTheQuestionCost() throws SQLException {
        activities.findSimilarPairs(QUESTION);

        assertEquals(List.of(List.of(8L, "fake-embedder")), usage());
    }

    @Test
    void find_wrongNumberOrSizeOfVectors_failsWithoutRetries() throws SQLException {
        vectorsReturned = List.of();
        assertFailsWithoutRetries("BadEmbeddingResponse", () -> activities.findSimilarPairs(QUESTION));

        vectorsReturned = List.of(vectorWithSimilarity(1.0), vectorWithSimilarity(1.0));
        assertFailsWithoutRetries("BadEmbeddingResponse", () -> activities.findSimilarPairs(QUESTION));

        vectorsReturned = List.of(new float[] { 1f, 0f, 0f });
        assertFailsWithoutRetries("BadEmbeddingResponse", () -> activities.findSimilarPairs(QUESTION));

        assertEquals(3, usage().size(), "the provider answered each time, so each one still counts");
    }

    @Test
    void find_providerErrors_areRetriedOnlyWhenRetryingCanHelp() throws SQLException {
        embeddingThrows = new AiProviderException("429", true, "ProviderRateLimited");
        assertSame(embeddingThrows,
                assertThrows(AiProviderException.class, () -> activities.findSimilarPairs(QUESTION)));

        embeddingThrows = new AiProviderException("401", false, "ProviderAuthFailed");
        assertFailsWithoutRetries("ProviderAuthFailed", () -> activities.findSimilarPairs(QUESTION));

        assertTrue(usage().isEmpty(), "a failed call costs nothing, so nothing is recorded");
    }

    // -------------- writeReply --------------

    @Test
    void write_returnsTheModelsText_tidied() {
        modelWrites = "\n  Yes, we ship to Canada.  \n";

        assertEquals(new AnswerReply(true, "Yes, we ship to Canada."), activities.writeReply(QUESTION, PAIRS));
    }

    @Test
    void write_sendsTheRulesApartFromTheCustomersText() {
        activities.writeReply(QUESTION, PAIRS);

        assertEquals(List.of(List.of(AnswerPrompt.instructions(), AnswerPrompt.build(QUESTION, PAIRS))), generateCalls);
        assertFalse(generateCalls.get(0).get(0).contains(QUESTION), "the question never sits among the rules");
    }

    @Test
    void write_withoutPairs_givesTheFallback_andNeverAsksTheModel() throws SQLException {
        assertEquals(AnswerReply.fallback(), activities.writeReply(QUESTION, List.of()));

        assertTrue(generateCalls.isEmpty(), "with nothing to go on, the model could only guess");
        assertTrue(usage().isEmpty());
    }

    @Test
    void write_noAnswerOrEmptyText_givesTheFallback() {
        for (String text : new String[] { "NO_ANSWER", " NO_ANSWER.\n", "Sorry! NO_ANSWER", "", "  \n", null }) {
            modelWrites = text;
            assertEquals(AnswerReply.fallback(), activities.writeReply(QUESTION, PAIRS), "model wrote: " + text);
        }
    }

    @Test
    void write_recordsWhatTheReplyCost_evenForNoAnswer() throws SQLException {
        modelWrites = "NO_ANSWER";

        activities.writeReply(QUESTION, PAIRS);

        assertEquals(List.of(List.of(120L, "fake-writer")), usage());
    }

    @Test
    void write_providerErrors_areRetriedOnlyWhenRetryingCanHelp() throws SQLException {
        generationThrows = new AiProviderException("503", true, "ProviderUnavailable");
        assertSame(generationThrows,
                assertThrows(AiProviderException.class, () -> activities.writeReply(QUESTION, PAIRS)));

        generationThrows = new AiProviderException("401", false, "ProviderAuthFailed");
        assertFailsWithoutRetries("ProviderAuthFailed", () -> activities.writeReply(QUESTION, PAIRS));

        assertTrue(usage().isEmpty(), "a failed call costs nothing, so nothing is recorded");
    }

    // -------------- daily cap --------------

    @Test
    void atTheDailyCap_bothActivitiesStop_withoutCallingTheProvider() throws SQLException {
        insertUsage(Shared.ANSWER_TOKENS_PER_DAY, "1 hour");

        assertFailsWithoutRetries("DailyTokenCapReached", () -> activities.findSimilarPairs(QUESTION));
        assertFailsWithoutRetries("DailyTokenCapReached", () -> activities.writeReply(QUESTION, PAIRS));

        assertTrue(questionsEmbedded.isEmpty());
        assertTrue(generateCalls.isEmpty());
    }

    @Test
    void justUnderTheCap_orUsageOlderThan24Hours_stillRuns() throws SQLException {
        insertUsage(Shared.ANSWER_TOKENS_PER_DAY - 1, "1 hour");
        insertUsage(Shared.ANSWER_TOKENS_PER_DAY, "25 hours");

        assertTrue(activities.writeReply(QUESTION, PAIRS).answered());
    }

    @Test
    void workflow3sUsage_doesNotCountTowardsThisCap() throws SQLException {
        TestDatabase.update("INSERT INTO embedding_usage (tokens, entries, model) VALUES (?, 1, 'm')",
                Shared.ANSWER_TOKENS_PER_DAY);

        assertTrue(activities.writeReply(QUESTION, PAIRS).answered());
    }
}