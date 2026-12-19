package fuchsia;

/** One stored pair found by the search, and how close it is to the question (1.0 = same meaning). */
public record RetrievedPair(String question, String answer, double similarity) {
    
}