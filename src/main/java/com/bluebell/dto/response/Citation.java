package com.bluebell.dto.response;

import java.util.UUID;

// Source attribution for a RAG answer
public record Citation(
        UUID documentId,
        String fileName,
        int chunkIndex,
        String snippet,
        double similarity
) {
    private static final int MAX_SNIPPET_LENGTH = 200;

    public static Citation from(RetrievedChunk chunk) {
        String text = chunk.content().trim();
        String snippet = text.length() > MAX_SNIPPET_LENGTH
                ? text.substring(0, MAX_SNIPPET_LENGTH) + "..."
                : text;
        return new Citation(
                chunk.documentId(),
                chunk.fileName(),
                chunk.chunkIndex(),
                snippet,
                Math.round(chunk.similarity() * 1000.0) / 1000.0
        );
    }
}
