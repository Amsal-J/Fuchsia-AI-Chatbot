package fuchsia;

import java.util.Set;

/** One customer question, already checked and with personal details removed. */
public record AnswerRequest(String question) {

    public AnswerRequest{
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("Question must not be blank");
        }
    }

    /** The way in for anything a customer typed. Runs BEFORE Temporal, so the raw text never reaches its history. */
    public static AnswerRequest of(String typed) {
        String question;
        if (typed == null) {
            question = "";
        } else {
            question = typed.strip();
        }
        if (question.length() > Shared.MAX_QUESTION_CHARS) {
            throw new IllegalArgumentException("Question length is exceeding the maximum question character limit of " + Shared.MAX_QUESTION_CHARS + ".");
        }
        return new AnswerRequest(EmailQaParser.redact(question, Set.of()));
    }
}