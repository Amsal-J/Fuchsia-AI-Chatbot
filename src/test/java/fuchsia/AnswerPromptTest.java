package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class AnswerPromptTest {

    @Test
    void build_numbersThePairs_andPutsTheQuestionLast() {
        String prompt = AnswerPrompt.build("do you ship to Canada?", List.of(
                new RetrievedPair("Where do you ship?", "US and Canada", 0.9),
                new RetrievedPair("Do I pay duties?", "At checkout", 0.7)));

        assertEquals("Past answers:\n\n"
                + "1.\nQuestion: Where do you ship?\nAnswer: US and Canada\n\n"
                + "2.\nQuestion: Do I pay duties?\nAnswer: At checkout\n\n"
                + "Customer's question:\ndo you ship to Canada?", prompt);
    }

    @Test
    void instructions_useTheSameNoAnswerWordTheCodeLooksFor() {
        assertTrue(AnswerPrompt.instructions().contains(AnswerPrompt.NO_ANSWER));
    }
}