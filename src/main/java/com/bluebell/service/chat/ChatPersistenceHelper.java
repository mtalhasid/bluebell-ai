package com.bluebell.service.chat;

import com.bluebell.dto.response.ChatMessageResponse;
import com.bluebell.dto.response.ChatSessionResponse;
import com.bluebell.dto.response.Citation;
import com.bluebell.entity.ChatMessage;
import com.bluebell.entity.ChatSession;
import com.bluebell.entity.Role;
import com.bluebell.entity.User;
import com.bluebell.exception.AppException;
import com.bluebell.repository.ChatMessageRepository;
import com.bluebell.repository.ChatSessionRepository;
import com.bluebell.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
class ChatPersistenceHelper {

    private final UserRepository userRepository;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final CacheManager cacheManager;

    User getRequiredUser(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new AppException("User not found", HttpStatus.NOT_FOUND));
    }

    ChatSession getSession(UUID sessionId, UUID userId) {
        return sessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new AppException("Session not found", HttpStatus.NOT_FOUND));
    }

    List<ChatMessage> getSessionMessages(UUID sessionId) {
        return messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
    }

    ChatSession saveUserTurn(User user, ChatSession existingSession, String prompt) {
        ChatSession session = existingSession != null
                ? existingSession
                : saveNewSession(user, ChatStreamHelper.fallbackTitle(prompt));
        saveMessage(session, Role.USER, prompt, null);
        return session;
    }

    ChatSession saveNewSession(User user, String title) {
        return sessionRepository.save(ChatSession.builder()
                .user(user)
                .title(title)
                .build());
    }

    void saveMessage(ChatSession session, Role role, String content, List<Citation> citations) {
        messageRepository.save(ChatMessage.builder()
                .session(session)
                .role(role)
                .content(content)
                .citations(citations)
                .build());
    }

    void evictHistoryCache(UUID userId, UUID sessionId) {
        try {
            Cache historyCache = cacheManager.getCache("history");
            if (historyCache != null) {
                historyCache.evict(userId + ":" + sessionId + ":v2");
            }
        } catch (Exception e) {
            log.warn("Redis cache eviction failed for session {}: {}", sessionId, e.getMessage());
        }
    }

    List<ChatMessageResponse> getSessionHistory(UUID userId, UUID sessionId) {
        ChatSession session = getSession(sessionId, userId);
        return getSessionMessages(session.getId()).stream()
                .map(m -> new ChatMessageResponse(
                        m.getRole(),
                        m.getContent(),
                        m.getCreatedAt(),
                        ChatStreamHelper.citationsForAnswer(
                                m.getContent(),
                                m.getCitations() != null ? m.getCitations() : List.of())))
                .toList();
    }

    Page<ChatSessionResponse> getUserSessions(UUID userId, String search, Pageable pageable) {
        Page<ChatSession> sessions = (search != null && !search.isBlank())
                ? sessionRepository.findByUserIdAndTitleContainingIgnoreCase(userId, search, pageable)
                : sessionRepository.findByUserIdOrderByCreatedAtDesc(userId, pageable);

        return sessions.map(s -> new ChatSessionResponse(s.getId(), s.getTitle(), s.getCreatedAt()));
    }

    void deleteSession(UUID userId, UUID sessionId) {
        ChatSession session = getSession(sessionId, userId);
        sessionRepository.delete(session);
    }
}
