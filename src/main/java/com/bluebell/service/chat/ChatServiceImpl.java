package com.bluebell.service.chat;

import com.bluebell.config.GroqProperties;
import com.bluebell.config.RagProperties;
import com.bluebell.dto.request.ChatRequest;
import com.bluebell.dto.response.*;
import com.bluebell.entity.*;
import com.bluebell.exception.AppException;
import com.bluebell.repository.ChatMessageRepository;
import com.bluebell.repository.ChatSessionRepository;
import com.bluebell.repository.DocumentRepository;
import com.bluebell.repository.UserRepository;
import com.bluebell.service.rag.VectorStoreService;
import com.bluebell.service.ratelimit.RateLimitService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class ChatServiceImpl implements ChatService {

    private static final String EMPTY_ANSWER_ERROR =
            "AI service returned an empty answer after retry. Please try again.";

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final DocumentRepository documentRepository;
    private final UserRepository userRepository;
    private final VectorStoreService vectorStoreService;
    private final LlmService llmService;
    private final GroqProperties groqProperties;
    private final RagProperties ragProperties;
    private final RateLimitService rateLimitService;
    private final CacheManager cacheManager;
    private final ObjectMapper objectMapper;

    private record PreparedChat(
            User user,
            ChatSession session,
            List<ChatMessage> history,
            List<RetrievedChunk> chunks,
            boolean noRelevantContext
    ) {}

    @Override
    @Transactional
    @CacheEvict(value = "history", key = "#request.sessionId + ':v2'", condition = "#request.sessionId != null")
    public ChatResponse chat(UUID userId, ChatRequest request) {
        int chatCredits = chatCredits(request.responseStyle());
        boolean chatLimitCounted = rateLimitService.checkChatLimit(userId, chatCredits);
        try {
            return processChat(userId, request, () -> {});
        } catch (EmptyAnswerException e) {
            refundChatLimit(userId, chatCredits, chatLimitCounted);
            throw new AppException(EMPTY_ANSWER_ERROR, HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    @Transactional
    public ChatResponse chatWithEvaluation(
            UUID userId, ChatRequest request, Runnable beforeGroqCall) {
        return processChat(userId, request, beforeGroqCall);
    }

    private ChatResponse processChat(UUID userId, ChatRequest request, Runnable beforeGroqCall) {
        PreparedChat prep = prepareChat(userId, request);

        if (prep.noRelevantContext()) {
            ChatSession session = prep.session() != null
                    ? prep.session()
                    : saveNewSession(prep.user(), fallbackTitle(request.prompt()));
            saveMessage(session, Role.USER, request.prompt(), null);
            saveMessage(session, Role.MODEL, PromptTemplates.REFUSAL_REPLY, List.of());
            return new ChatResponse(session.getId(), PromptTemplates.REFUSAL_REPLY, List.of());
        }

        beforeGroqCall.run();
        LlmResult llmResponse = llmService.generateResponse(
                prep.history(),
                request.prompt(),
                prep.chunks(),
                groqProperties.chatMaxTokens(),
                groqProperties.chatReasoningEffort());
        if (hasBlankAnswer(llmResponse)) {
            beforeGroqCall.run();
            llmResponse = llmService.generateResponse(
                    prep.history(),
                    request.prompt(),
                    prep.chunks(),
                    groqProperties.chatMaxTokens(),
                    groqProperties.chatReasoningEffort());
            if (hasBlankAnswer(llmResponse)) {
                throw new EmptyAnswerException();
            }
        }

        List<Citation> citations = citationsForAnswer(
                llmResponse.answer(), prep.chunks().stream().map(Citation::from).toList());

        ChatSession session = prep.session() != null
                ? prep.session()
                : saveNewSession(prep.user(), llmResponse.title() != null ? llmResponse.title() : "New Chat");

        saveMessage(session, Role.USER, request.prompt(), null);
        saveMessage(session, Role.MODEL, llmResponse.answer(), citations);

        return new ChatResponse(session.getId(), llmResponse.answer(), citations);
    }

    @Override
    public Flux<ServerSentEvent<String>> streamChat(UUID userId, ChatRequest request) {
        int chatCredits = chatCredits(request.responseStyle());
        boolean chatLimitCounted = rateLimitService.checkChatLimit(userId, chatCredits);

        return Flux.create(sink -> {
            AtomicReference<Disposable> activeStream = new AtomicReference<>();

            Disposable prepTask = Schedulers.boundedElastic().schedule(() -> {
                try {
                    PreparedChat prep = prepareChat(userId, request, event -> {
                        if (!sink.isCancelled()) {
                            sink.next(event);
                        }
                    });
                    if (sink.isCancelled()) {
                        return;
                    }

                    // Persist session and user message before emitting meta/tokens
                    ChatSession session = prep.session() != null
                            ? prep.session()
                            : saveNewSession(prep.user(), fallbackTitle(request.prompt()));
                    saveMessage(session, Role.USER, request.prompt(), null);

                    List<Citation> citations = prep.chunks().stream().map(Citation::from).toList();
                    sink.next(sse("meta", toJson(Map.of("sessionId", session.getId()))));

                    if (prep.noRelevantContext()) {
                        saveMessage(session, Role.MODEL, PromptTemplates.REFUSAL_REPLY, List.of());
                        evictCaches(session.getId());
                        sink.next(sse("token", toJson(Map.of("text", PromptTemplates.REFUSAL_REPLY))));
                        sink.next(sse("done", "[DONE]"));
                        sink.complete();
                        return;
                    }

                    sink.next(statusEvent("generating", "Writing the answer..."));

                    StringBuilder fullReply = new StringBuilder();
                    Flux<String> answerStream = llmService.streamResponse(
                                    prep.history(),
                                    request.prompt(),
                                    prep.chunks(),
                                    groqProperties.model(),
                                    groqProperties.chatMaxTokens(),
                                    groqProperties.chatReasoningEffort(),
                                    request.responseStyle())
                            .switchIfEmpty(Flux.defer(() -> llmService.streamResponse(
                                    prep.history(),
                                    request.prompt(),
                                    prep.chunks(),
                                    groqProperties.model(),
                                    groqProperties.chatMaxTokens(),
                                    groqProperties.chatReasoningEffort(),
                                    request.responseStyle())));
                    Disposable streamSub = answerStream
                            .doOnNext(fullReply::append)
                            .map(token -> sse("token", toJson(Map.of("text", token))))
                            .subscribe(
                                    event -> {
                                        if (!sink.isCancelled()) {
                                            sink.next(event);
                                        }
                                    },
                                    err -> {
                                        log.error("SSE stream error for session {}: {}", session.getId(), err.getMessage(), err);
                                        if (!sink.isCancelled()) {
                                            sink.next(sse("error", toJson(Map.of("message", "AI service temporarily unavailable"))));
                                            sink.complete();
                                        }
                                    },
                                    () -> {
                                        String answer = fullReply.toString();
                                        if (answer.isBlank()) {
                                            refundChatLimit(userId, chatCredits, chatLimitCounted);
                                            evictCaches(session.getId());
                                            if (!sink.isCancelled()) {
                                                sink.next(sse("error", toJson(Map.of(
                                                        "message", EMPTY_ANSWER_ERROR))));
                                                sink.complete();
                                            }
                                            return;
                                        }
                                        List<Citation> answerCitations = citationsForAnswer(answer, citations);
                                        saveMessage(session, Role.MODEL, answer, answerCitations);
                                        evictCaches(session.getId());
                                        if (!isRefusal(answer) && !sink.isCancelled()) {
                                            sink.next(sse("citations", toJson(answerCitations)));
                                        }
                                        if (!sink.isCancelled()) {
                                            sink.next(sse("done", "[DONE]"));
                                            sink.complete();
                                        }
                                    }
                            );
                    activeStream.set(streamSub);
                    if (sink.isCancelled()) {
                        streamSub.dispose();
                    }
                } catch (CancellationException ignored) {
                    // Client disconnected during preparation
                } catch (Exception e) {
                    if (!sink.isCancelled()) {
                        log.error("SSE preparation failed for user {}: {}", userId, e.getMessage(), e);
                        String message = (e instanceof AppException appEx)
                                ? appEx.getMessage()
                                : "AI service temporarily unavailable";
                        sink.next(sse("error", toJson(Map.of("message", message))));
                        sink.complete();
                    }
                }
            });

            sink.onCancel(() -> {
                prepTask.dispose();
                Disposable streamSub = activeStream.get();
                if (streamSub != null) {
                    streamSub.dispose();
                }
            });
        });
    }

    private PreparedChat prepareChat(UUID userId, ChatRequest request) {
        return prepareChat(userId, request, event -> {});
    }

    private PreparedChat prepareChat(
            UUID userId, ChatRequest request, Consumer<ServerSentEvent<String>> statusEmitter) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new AppException("User not found", HttpStatus.NOT_FOUND));

        ChatSession session = null;
        List<ChatMessage> history = List.of();

        if (request.sessionId() != null) {
            session = sessionRepository.findByIdAndUserId(request.sessionId(), userId)
                    .orElseThrow(() -> new AppException("Session not found", HttpStatus.NOT_FOUND));
            history = messageRepository.findBySessionIdOrderByCreatedAtAsc(session.getId());
        }

        List<RetrievedChunk> chunks = List.of();
        boolean useRag = request.documentId() != null
                || documentRepository.existsByUserIdAndStatus(userId, DocumentStatus.READY);

        boolean noRelevantContext = false;
        if (useRag) {
            checkNotCancelled();
            statusEmitter.accept(statusEvent("searching", "Searching your documents..."));

            String searchQuery = history.isEmpty()
                    ? request.prompt()
                    : llmService.rewriteQuery(history, request.prompt());
            checkNotCancelled();

            VectorStoreService.RetrievalResult initialRetrieval =
                    vectorStoreService.retrieveWithScore(userId, searchQuery, request.documentId());
            chunks = initialRetrieval.chunks();
            Double preRetryTopScore = initialRetrieval.topScore();
            Double postRetryTopScore = null;
            boolean retried = false;
            boolean hitAfterRetry = false;

            if (chunks.isEmpty() && Boolean.TRUE.equals(ragProperties.retryEnabled())) {
                checkNotCancelled();
                retried = true;
                statusEmitter.accept(statusEvent("retrying", "Nothing found, rephrasing your question..."));

                String rephrased = llmService.rephraseForWeakRetrieval(searchQuery);
                checkNotCancelled();

                VectorStoreService.RetrievalResult retryRetrieval =
                        vectorStoreService.retrieveWithScore(userId, rephrased, request.documentId());
                chunks = retryRetrieval.chunks();
                postRetryTopScore = retryRetrieval.topScore();
                hitAfterRetry = !chunks.isEmpty();
            }

            log.info("RAG retrieval complete (retried: {}, hit after retry: {}, pre-retry top score: {}, post-retry top score: {})",
                    retried, hitAfterRetry, preRetryTopScore, postRetryTopScore);

            if (!chunks.isEmpty()) {
                statusEmitter.accept(statusEvent("found", "Found " + chunks.size() + " relevant sections"));
            }
            noRelevantContext = chunks.isEmpty();
        }

        return new PreparedChat(user, session, history, chunks, noRelevantContext);
    }

    private void checkNotCancelled() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Client disconnected");
        }
    }

    private boolean hasBlankAnswer(LlmResult result) {
        return result == null || result.answer() == null || result.answer().isBlank();
    }

    static int chatCredits(String responseStyle) {
        return "detailed".equalsIgnoreCase(responseStyle == null ? "" : responseStyle.trim()) ? 3 : 1;
    }

    private void refundChatLimit(UUID userId, int chatCredits, boolean chatLimitCounted) {
        if (!chatLimitCounted) {
            return;
        }
        try {
            rateLimitService.refundChatLimit(userId, chatCredits);
        } catch (RuntimeException e) {
            log.error("Failed to refund daily chat limit after an empty answer for user {}", userId, e);
        }
    }

    private ServerSentEvent<String> statusEvent(String step, String message) {
        return sse("status", toJson(Map.of("step", step, "message", message)));
    }

    private ServerSentEvent<String> sse(String event, String data) {
        return ServerSentEvent.<String>builder().event(event).data(data).build();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }

    private void evictCaches(UUID sessionId) {
        try {
            Cache historyCache = cacheManager.getCache("history");
            if (historyCache != null) {
                historyCache.evict(sessionId + ":v2");
            }
        } catch (Exception e) {
            log.warn("Redis cache eviction failed for session {}: {}", sessionId, e.getMessage());
        }
    }

    private ChatSession saveNewSession(User user, String title) {
        return sessionRepository.save(ChatSession.builder()
                .user(user)
                .title(title)
                .build());
    }

    private void saveMessage(ChatSession session, Role role, String content, List<Citation> citations) {
        messageRepository.save(ChatMessage.builder()
                .session(session)
                .role(role)
                .content(content)
                .citations(citations)
                .build());
    }

    private List<Citation> citationsForAnswer(String answer, List<Citation> citations) {
        return isRefusal(answer) ? List.of() : citations;
    }

    private boolean isRefusal(String answer) {
        return answer != null && PromptTemplates.REFUSAL_REPLY.equals(answer.trim());
    }

    private String fallbackTitle(String prompt) {
        String title = Arrays.stream(prompt.trim().split("\\s+"))
                .limit(5)
                .collect(Collectors.joining(" "));
        return title.isBlank() ? "Document Q&A" : title;
    }

    public static final class EmptyAnswerException extends RuntimeException {
        public EmptyAnswerException() {
            super(EMPTY_ANSWER_ERROR);
        }
    }

    @Override
    public Page<ChatSessionResponse> getUserSessions(UUID userId, String search, Pageable pageable) {
        Page<ChatSession> sessions = (search != null && !search.isBlank())
                ? sessionRepository.findByUserIdAndTitleContainingIgnoreCase(userId, search, pageable)
                : sessionRepository.findByUserIdOrderByCreatedAtDesc(userId, pageable);

        return sessions.map(s -> new ChatSessionResponse(s.getId(), s.getTitle(), s.getCreatedAt()));
    }

    @Override
    @Cacheable(value = "history", key = "#sessionId + ':v2'")
    public List<ChatMessageResponse> getSessionHistory(UUID userId, UUID sessionId) {
        ChatSession session = sessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new AppException("Session not found", HttpStatus.NOT_FOUND));

        return messageRepository.findBySessionIdOrderByCreatedAtAsc(session.getId()).stream()
                .map(m -> new ChatMessageResponse(
                        m.getRole(),
                        m.getContent(),
                        m.getCreatedAt(),
                        citationsForAnswer(m.getContent(),
                                m.getCitations() != null ? m.getCitations() : List.of())))
                .toList();
    }

    @Override
    @Transactional
    @CacheEvict(value = "history", key = "#sessionId + ':v2'")
    public void deleteSession(UUID userId, UUID sessionId) {
        ChatSession session = sessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new AppException("Session not found", HttpStatus.NOT_FOUND));
        sessionRepository.delete(session);
    }
}
