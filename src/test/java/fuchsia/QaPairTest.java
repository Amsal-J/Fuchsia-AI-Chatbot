package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** QaPair's blank checks and the fingerprint used to block duplicate pairs. */
class QaPairTest {

    private static String fp(String question, String answer) {
        return new QaPair(question, answer).fingerprint();
    }

    // ---------- blank checks ----------

    @Test
    void validPair_keepsItsTextExactlyAsGiven() {
        QaPair pair = new QaPair("  What are your HOURS? ", "9 to 5");

        assertEquals("  What are your HOURS? ", pair.question());   // normalizing is only for the fingerprint
        assertEquals("9 to 5", pair.answer());
    }

    @Test
    void blankOrMissingQuestion_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> new QaPair(null, "9 to 5"));
        assertThrows(IllegalArgumentException.class, () -> new QaPair("", "9 to 5"));
        assertThrows(IllegalArgumentException.class, () -> new QaPair("  \n\t ", "9 to 5"));
    }

    @Test
    void blankOrMissingAnswer_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> new QaPair("What are your hours?", null));
        assertThrows(IllegalArgumentException.class, () -> new QaPair("What are your hours?", ""));
        assertThrows(IllegalArgumentException.class, () -> new QaPair("What are your hours?", "  \n\t "));
    }

    // ---------- fingerprint ----------

    @Test
    void fingerprint_isTheSha256OfTheNormalizedTextJoinedByANewline() {
        // sha256("what are your hours?\n9 to 5"), worked out independently
        assertEquals("1788f1fa39d5bde09c3c65eabf735b9d0d0b9f024d61dbbbcef9675f40a79e26",
                fp("What are your hours?", "9 to 5"));
    }

    @Test
    void fingerprint_is64HexCharacters() {
        assertTrue(fp("q", "a").matches("[0-9a-f]{64}"));
    }

    @Test
    void samePair_alwaysGetsTheSameFingerprint() {
        assertEquals(fp("What are your hours?", "9 to 5"), fp("What are your hours?", "9 to 5"));
    }

    @Test
    void capitalsAndExtraWhitespace_doNotChangeTheFingerprint() {
        String clean = fp("What are your hours?", "9 to 5");

        assertEquals(clean, fp("WHAT ARE YOUR HOURS?", "9 TO 5"));
        assertEquals(clean, fp("  What are   your hours?  ", " 9  to 5 "));
        assertEquals(clean, fp("What are\nyour\thours?", "9\r\nto 5"));   // line breaks and tabs count as spaces
    }

    @Test
    void differentQuestionOrAnswer_changesTheFingerprint() {
        String original = fp("What are your hours?", "9 to 5");

        assertNotEquals(original, fp("What are your hours?", "10 to 6"));
        assertNotEquals(original, fp("Where are you located?", "9 to 5"));
    }

    @Test
    void separator_keepsTheQuestionAndAnswerApart() {
        // Without a separator both would hash "abc"
        assertNotEquals(fp("ab", "c"), fp("a", "bc"));
    }

    @Test
    void swappingQuestionAndAnswer_changesTheFingerprint() {
        assertNotEquals(fp("Do you ship?", "Yes"), fp("Yes", "Do you ship?"));
    }

        // ---------- embedding text ----------

    @Test
    void embeddingText_labelsTheQuestionAndAnswerOnSeparateLines() {
        assertEquals("Question: What are your hours?\nAnswer: 9 to 5",
                new QaPair("What are your hours?", "9 to 5").embeddingText());
    }

    @Test
    void embeddingText_keepsTheOriginalText() {
        // Unlike the fingerprint: no lowercasing, no squashing of spaces
        assertEquals("Question:   WHAT are your hours? \nAnswer: 9 TO 5",
                new QaPair("  WHAT are your hours? ", "9 TO 5").embeddingText());
    }
}