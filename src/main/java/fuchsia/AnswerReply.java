package fuchsia;

/** What goes back to the customer. answered = false means "show the support form". */
public record AnswerReply(boolean answered, String text) {

    public static AnswerReply fallback() {
        return new AnswerReply(false, "I'm not sure about that one. Try reaching out to the support team at: " + Shared.SUPPORT_FORM_URL);
    }
}