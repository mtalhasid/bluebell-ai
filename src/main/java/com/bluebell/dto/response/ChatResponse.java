package com.bluebell.dto.response;

import java.util.List;
import java.util.UUID;

public record ChatResponse(
    UUID sessionId,
    String reply,
    List<Citation> citations
) {
    public ChatResponse(UUID sessionId, String reply) {
        this(sessionId, reply, List.of());
    }
}
