package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** The way in for a customer's question: what's refused, and what's cleaned out before Temporal sees it. */
class AnswerRequestTest {

    private static String refusal(String typed) {
        return assertThrows(IllegalArgumentException.class, () -> AnswerRequest.of(typed)).getMessage();
    }

    @Test
    void ordinaryQuestion_isKeptAsTyped_withoutTheSpacesAround() {
        assertEquals("Do you ship to Canada?", AnswerRequest.of("  Do you ship to Canada? \n").question());
    }

    @Test
    void nullAndBlankQuestions_areRefused() {
        for (String typed : new String[] { null, "", "   ", "\n\t" }) {
            assertEquals("Question must not be blank", refusal(typed));
        }
    }

    @Test
    void questionAtTheLimit_isAccepted_andOneMoreCharacterIsNot() {
        String atLimit = "a".repeat(Shared.MAX_QUESTION_CHARS);

        assertEquals(atLimit, AnswerRequest.of(atLimit).question());
        assertTrue(refusal(atLimit + "a").contains(String.valueOf(Shared.MAX_QUESTION_CHARS)),
                "the message should say what the limit is");
    }

    @Test
    void spacesAroundTheQuestion_dontCountTowardsTheLimit() {
        String atLimit = "a".repeat(Shared.MAX_QUESTION_CHARS);

        assertEquals(atLimit, AnswerRequest.of("   " + atLimit + "   ").question());
    }

    @Test
    void personalDetails_areReplaced() {
        assertEquals("Where is order [order number]? I'm at [email] or [phone]",
                AnswerRequest.of("Where is order #48213? I'm at pat@example.com or 416-555-0182").question());
    }

    @Test
    void redactingIsAllowedToMakeItLongerThanTheLimit() {
        // "a@b.co" is shorter than "[email]": the customer typed a legal length, so it must still go through
        String typed = "a@b.co " + "a".repeat(Shared.MAX_QUESTION_CHARS - 7);

        assertEquals(Shared.MAX_QUESTION_CHARS, typed.length());
        assertTrue(AnswerRequest.of(typed).question().startsWith("[email] "));
    }

    @Test
    void questionThatIsOnlyALink_isRefusedAsBlank() {
        assertEquals("Question must not be blank", refusal("https://example.com/some/page"));
    }
}