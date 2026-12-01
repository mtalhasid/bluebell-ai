package com.bluebell.dto.response;

import com.bluebell.entity.DocumentStatus;

import java.time.LocalDateTime;
import java.util.UUID;

public record DocumentResponse(
        UUID id,
        String fileName,
        String contentType,
        DocumentStatus status,
        Integer chunkCount,
        String errorMessage,
        LocalDateTime createdAt
) {}
