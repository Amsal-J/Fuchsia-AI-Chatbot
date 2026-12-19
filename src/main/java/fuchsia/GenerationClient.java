package fuchsia;

/** Writes text with an AI model. Plain Java: no database, no Temporal, no provider names. */
public interface GenerationClient {
    /** Method to generate responses, uses a fixed ruleset on a prompt that
     * has the customer question and the pairs it needs to generate the response */
    GenerationResult generate(String instructions, String prompt);

    String model();
}