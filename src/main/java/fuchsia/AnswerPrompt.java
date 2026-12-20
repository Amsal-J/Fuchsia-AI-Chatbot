package fuchsia;

import java.util.List;

/** Builds what the model reads. All the wording lives here, the way the parser's rules live in EmailRules. */
final class AnswerPrompt {

    /** The exact reply the model must give when the pairs don't cover the question. */
    static final String NO_ANSWER = "NO_ANSWER";

    static String instructions() {
        throw new UnsupportedOperationException("Not built yet (Stage 2)");
    }

    static String build(String question, List<RetrievedPair> pairs) {
        throw new UnsupportedOperationException("Not built yet (Stage 2)");
    }

    private AnswerPrompt() {}
}