package com.bluebell.dto.response;

import java.util.UUID;

public record RetrievedChunk(
        UUID chunkId,
        UUID documentId,
        String fileName,
        int chunkIndex,
        String content,
        double similarity
) {}
