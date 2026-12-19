package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class AnswerReplyTest {

    @Test
    void fallback_isNotAnAnswer_andEndsWithTheSupportForm() {
        AnswerReply reply = AnswerReply.fallback();

        assertFalse(reply.answered());
        // Last, with nothing after it: some apps would pull a full stop into the link and break it
        assertTrue(reply.text().endsWith(Shared.SUPPORT_FORM_URL), reply.text());
    }
}