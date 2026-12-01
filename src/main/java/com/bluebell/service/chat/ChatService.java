package com.bluebell.service.chat;

import com.bluebell.dto.request.ChatRequest;
import com.bluebell.dto.response.ChatMessageResponse;
import com.bluebell.dto.response.ChatResponse;
import com.bluebell.dto.response.ChatSessionResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.UUID;

public interface ChatService {
    ChatResponse chat(UUID userId, ChatRequest request);
    Flux<ServerSentEvent<String>> streamChat(UUID userId, ChatRequest request);
    Page<ChatSessionResponse> getUserSessions(UUID userId, String search, Pageable pageable);
    List<ChatMessageResponse> getSessionHistory(UUID userId, UUID sessionId);
    void deleteSession(UUID userId, UUID sessionId);
}
