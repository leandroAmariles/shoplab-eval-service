package com.shoplab.eval.infrastructure.in.rest.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Body of the API of the evaluation history (contracts/eval-runs-api.md); a key that is not defined is refused. */
public record RetrievalConfigRequest(@JsonProperty("top_k") Integer topK,
        @JsonProperty("similarity_threshold") Double similarityThreshold,
        @JsonProperty("max_context_characters") Integer maxContextCharacters, Integer depth,
        List<Integer> ks, @JsonProperty("search_mode") String searchMode) {

    public RetrievalConfigRequest(Integer topK, Double similarityThreshold, Integer maxContextCharacters,
            Integer depth, List<Integer> ks) {
        this(topK, similarityThreshold, maxContextCharacters, depth, ks, null);
    }

    @JsonAnySetter
    void unknown(String key, Object value) {
        UnknownProperty.reject(key);
    }
}
