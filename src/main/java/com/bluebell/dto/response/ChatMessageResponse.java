package com.bluebell.dto.response;

import com.bluebell.entity.Role;
import java.time.LocalDateTime;
import java.util.List;

public record ChatMessageResponse(
    Role role,
    String content,
    LocalDateTime createdAt,
    List<Citation> citations
) {
    public ChatMessageResponse(Role role, String content, LocalDateTime createdAt) {
        this(role, content, createdAt, List.of());
    }
}
