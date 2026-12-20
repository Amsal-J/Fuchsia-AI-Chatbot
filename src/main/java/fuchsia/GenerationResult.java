package fuchsia;

/** What one generation request gave back: the text, and how many tokens it cost. */
public record GenerationResult(String text, long tokensUsed) {}
