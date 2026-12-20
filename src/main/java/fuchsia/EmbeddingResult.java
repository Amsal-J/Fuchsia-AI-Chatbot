package fuchsia;

import java.util.List;

/** What one embedding request gave back: one vector per text, and how many tokens it cost. */
public record EmbeddingResult(List<float[]> vectors, long tokensUsed) {}