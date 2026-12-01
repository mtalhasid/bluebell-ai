package com.bluebell.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "rag")
public record RagProperties(
        int batchSize,
        double similarityThreshold,
        int topK,
        int chunkSize,
        int chunkOverlap,
        Boolean retryEnabled,
        Integer rewriteTimeoutMs,
        Double relativeScoreCutoff
) {
    public RagProperties {
        if (retryEnabled == null) {
            retryEnabled = true;
        }
        if (rewriteTimeoutMs == null || rewriteTimeoutMs <= 0) {
            rewriteTimeoutMs = 3000;
        }
        if (relativeScoreCutoff == null) {
            relativeScoreCutoff = 0.15;
        } else if (relativeScoreCutoff < 0) {
            throw new IllegalArgumentException("rag.relative-score-cutoff must not be negative");
        }
    }
}
