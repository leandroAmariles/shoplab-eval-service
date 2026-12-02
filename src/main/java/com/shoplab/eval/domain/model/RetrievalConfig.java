package com.shoplab.eval.domain.model;

import java.util.List;

/**
 * How the assistant retrieves context. {@code depth}, {@code ks} and {@code searchMode} are only present in a
 * retrieval measurement; a run saved before the hybrid search (LAB-35) has no {@code searchMode}.
 */
public record RetrievalConfig(Integer topK, Double similarityThreshold, Integer maxContextCharacters, Integer depth,
        List<Integer> ks, String searchMode) {

    public RetrievalConfig(Integer topK, Double similarityThreshold, Integer maxContextCharacters, Integer depth,
            List<Integer> ks) {
        this(topK, similarityThreshold, maxContextCharacters, depth, ks, null);
    }
}
