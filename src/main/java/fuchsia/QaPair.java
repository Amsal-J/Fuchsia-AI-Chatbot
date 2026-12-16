package fuchsia;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** One question and its answer, pulled out of an email by the parser. */
public record QaPair(String question, String answer) {

/** Constructor that throws IllegalArgumentExecptions if a
 * null or blank question or answer trys to get through */
    public QaPair{
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("Question must not be blank");
        }
        if (answer == null || answer.isBlank()) {
            throw new IllegalArgumentException("Answer must not be blank");
        }
    }

    /** Private helper function to normalize a String variable */
    private static String normalize(String text) {
        return text.strip()
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("\\s+", " ");
    }

    /**
     * SHA-256 of the normalized question + answer, used to spot duplicates.
     * Normalized = lowercase, trimmed, and every run of whitespace turned into one space,
     * so "What are your hours?" and "  what are   your HOURS? " count as the same pair.
     */

    /** Function to create a fingerprint of a question/answer pair */
    public String fingerprint() {
        String combined = normalize(question) + "\n" + normalize(answer);

        return IngestionActivitiesImpl.sha256(combined.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The exact text sent to the embedding model: question and answer together,
     * labelled so the model can tell which part is which.
     */
    public String embeddingText() {
        return "Question: " + question + "\nAnswer: " + answer;
    }
}