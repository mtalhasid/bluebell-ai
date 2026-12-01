package com.bluebell.dto.request;

import jakarta.validation.constraints.NotBlank;
import java.util.UUID;

public record ChatRequest(
    @NotBlank(message = "Prompt cannot be empty")
    String prompt,

    UUID sessionId,

    UUID documentId,

    String responseStyle
) {
    public ChatRequest(String prompt, UUID sessionId) {
        this(prompt, sessionId, null, null);
    }

    public ChatRequest(String prompt, UUID sessionId, UUID documentId) {
        this(prompt, sessionId, documentId, null);
    }
}
