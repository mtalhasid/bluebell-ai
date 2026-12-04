package com.bluebell.service.chat;

import com.bluebell.config.GroqProperties;
import com.bluebell.config.RagProperties;
import com.bluebell.dto.external.GroqRequest;
import com.bluebell.dto.request.ChatRequest;
import com.bluebell.dto.response.ChatMessageResponse;
import com.bluebell.dto.response.ChatSessionResponse;
import com.bluebell.dto.response.Citation;
import com.bluebell.dto.response.RetrievedChunk;
import com.bluebell.entity.ChatMessage;
import com.bluebell.entity.ChatSession;
import com.bluebell.entity.DocumentStatus;
import com.bluebell.entity.Role;
import com.bluebell.entity.User;
import com.bluebell.exception.AppException;
import com.bluebell.repository.DocumentRepository;
import com.bluebell.service.llm.LlmService;
import com.bluebell.service.llm.PromptTemplates;
import com.bluebell.service.quota.ChatQuotaService;
import com.bluebell.service.rag.VectorStoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
@RequiredArgsConstructor
@Slf4j
public class ChatServiceImpl implements ChatService {

    private static final String EMPTY_ANSWER_ERROR =
            "AI service returned an empty answer after retry. Please try again.";

    private final ChatPersistenceHelper persistenceHelper;
    private final ChatStreamHelper streamHelper;
    private final DocumentRepository documentRepository;
    private final VectorStoreService vectorStoreService;
    private final LlmService llmService;
    private final GroqProperties groqProperties;
    private final RagProperties ragProperties;
    private final ChatQuotaService chatQuotaService;

    private record PreparedChat(
            User user,
            ChatSession session,
            List<ChatMessage> history,
            List<RetrievedChunk> chunks,
            boolean noRelevantContext
    ) {}

    private record StreamContext(
            UUID userId,
            UUID requestId,
            int credits,
            boolean counted,
            AtomicBoolean refunded
    ) {}

    @Override
    public Flux<ServerSentEvent<String>> streamChat(UUID userId, ChatRequest request) {
        // step 1 - calculate chat credits and check daily quota
        int credits = chatQuotaService.creditsForStyle(request.responseStyle());
        boolean counted = chatQuotaService.consumeCredits(userId, credits);
        StreamContext ctx = new StreamContext(userId, UUID.randomUUID(), credits, counted, new AtomicBoolean(false));

        // step 2 - create a Flux to handle the streaming of chat responses
        return Flux.create(sink -> {
            // step 3 - use disposable to stop the stream if the client disconnects
            AtomicReference<Disposable> activeStream = new AtomicReference<>();

            // step 4 - run the chat preparation and streaming in a background scheduler to avoid blocking the main thread
            Disposable prepTask = Schedulers.boundedElastic().schedule(() -> {
                try {
                    // step 5 - prepare the chat (retrieve context, history, etc.) and emit status events to the client
                    PreparedChat prep = prepareChat(userId, request, sink);

                    // step 6 - if an existing session is available use it, otherwise create a new one, save USER message, and emit meta event
                    ChatSession session = persistenceHelper.saveUserTurn(prep.user(), prep.session(), request.prompt());
                    sink.next(streamHelper.meta(session.getId()));

                    // STEP 7 MAIN - if unrelated question is asked, give refusal reply and DO NOT CALL GROQ. This is to prevent the model from hallucinating and giving wrong answers when there is no relevant context.
                    if (prep.noRelevantContext()) {
                        persistenceHelper.saveMessage(session, Role.MODEL, PromptTemplates.REFUSAL_REPLY, List.of());
                        persistenceHelper.evictHistoryCache(userId, session.getId());
                        sink.next(streamHelper.token(PromptTemplates.REFUSAL_REPLY));
                        sink.next(streamHelper.done());
                        sink.complete();
                        return;
                    }

                    // STEP 8 ACTUAL GROQ CALL - generate answer, stream tokens to the client, and save final answer + citations
                    Disposable llmSub = generateAndSaveAnswer(sink, ctx, prep, session, request);
                    activeStream.set(llmSub);
                    if (sink.isCancelled()) {
                        llmSub.dispose();
                    }
                } catch (CancellationException ignored) {
                    // Client disconnected during preparation (conservative policy: no refund on client cancel)
                } catch (Exception e) {
                    refundIfEligible(ctx);
                    if (!sink.isCancelled()) {
                        log.error("SSE preparation failed for user {}: {}", userId, e.getMessage(), e);
                        String message = (e instanceof AppException appEx)
                                ? appEx.getMessage()
                                : "AI service temporarily unavailable";
                        sink.next(streamHelper.error(message));
                        sink.complete();
                    }
                }
            });

            // Conservative billing policy: client cancellations do not trigger a credit refund
            sink.onCancel(() -> {
                prepTask.dispose();
                Disposable streamSub = activeStream.get();
                if (streamSub != null) {
                    streamSub.dispose();
                }
            });
        });
    }

    private Disposable generateAndSaveAnswer(
            FluxSink<ServerSentEvent<String>> sink,
            StreamContext ctx,
            PreparedChat prep,
            ChatSession session,
            ChatRequest request) {
        // step 1 - emit generating status and build system + history + RAG messages for Groq
        sink.next(streamHelper.status("generating", "Writing the answer..."));

        List<Citation> citations = prep.chunks().stream().map(Citation::from).toList();
        StringBuilder fullReply = new StringBuilder();
        List<GroqRequest.Message> messages = PromptTemplates.buildChatMessages(
                prep.history(), request.prompt(), prep.chunks(), request.responseStyle());

        // step 2 - call Groq SSE stream (retry once if Groq completes with an empty stream)
        Flux<String> answerStream = llmService.stream(
                        messages, groqProperties.model(), groqProperties.chatMaxTokens(),
                        groqProperties.chatReasoningEffort(), "ai")
                .switchIfEmpty(Flux.defer(() -> llmService.stream(
                        messages, groqProperties.model(), groqProperties.chatMaxTokens(),
                        groqProperties.chatReasoningEffort(), "ai")));

        // step 3 - everytime groq sends a token, append it to fullReply and forward as SSE
        return answerStream
                .doOnNext(fullReply::append)
                .map(streamHelper::token)
                .subscribe(
                        event -> {
                            if (!sink.isCancelled()) {
                                sink.next(event);
                            }
                        },
                        // step 4 - if groq errors mid-stream, refund credits and send error event to the client
                        err -> {
                            log.error("SSE stream error for session {}: {}", session.getId(), err.getMessage(), err);
                            refundIfEligible(ctx);
                            if (!sink.isCancelled()) {
                                sink.next(streamHelper.error("AI service temporarily unavailable"));
                                sink.complete();
                            }
                        },
                        // step 5 - handle completion of the stream, refund if blank, otherwise save final answer + citations to postgres and emit done
                        () -> {
                            String answer = fullReply.toString();
                            if (answer.isBlank()) {
                                refundIfEligible(ctx);
                                persistenceHelper.evictHistoryCache(ctx.userId(), session.getId());
                                if (!sink.isCancelled()) {
                                    sink.next(streamHelper.error(EMPTY_ANSWER_ERROR));
                                    sink.complete();
                                }
                                return;
                            }

                            List<Citation> answerCitations = ChatStreamHelper.citationsForAnswer(answer, citations);
                            persistenceHelper.saveMessage(session, Role.MODEL, answer, answerCitations);
                            persistenceHelper.evictHistoryCache(ctx.userId(), session.getId());
                            if (!ChatStreamHelper.isRefusal(answer) && !sink.isCancelled()) {
                                sink.next(streamHelper.citations(answerCitations));
                            }
                            if (!sink.isCancelled()) {
                                sink.next(streamHelper.done());
                                sink.complete();
                            }
                        }
                );
    }

    // prepare chat for stream response - authenticate, load session/history, and run RAG retrieval
    private PreparedChat prepareChat(
            UUID userId, ChatRequest request, FluxSink<ServerSentEvent<String>> sink) {
        // step 1 - authenticate
        User user = persistenceHelper.getRequiredUser(userId);

        // step 2 - if sessionId is provided, fetch the session and its message history
        ChatSession session = null;
        List<ChatMessage> history = List.of();
        if (request.sessionId() != null) {
            session = persistenceHelper.getSession(request.sessionId(), userId);
            history = persistenceHelper.getSessionMessages(session.getId());
        }

        // step 3 - decide whether to use RAG (scoped to documentId, or user has at least one READY doc)
        List<RetrievedChunk> chunks = List.of();
        boolean useRag = request.documentId() != null
                || documentRepository.existsByUserIdAndStatus(userId, DocumentStatus.READY);

        boolean noRelevantContext = false;
        if (useRag) {
            checkNotCancelled(sink);
            sink.next(streamHelper.status("searching", "Searching your documents..."));

            // step 3a - rewrite the query if there is history (instead of "what about it", ask a standalone question using prior context)
            String searchQuery = history.isEmpty()
                    ? request.prompt()
                    : llmService.rewriteQuery(history, request.prompt());
            checkNotCancelled(sink);

            // step 3b - vector db retrieval with score (perform dense search, dense similarity filtering, hybrid search, relative score filtering)
            VectorStoreService.RetrievalResult initialRetrieval =
                    vectorStoreService.retrieveWithScore(userId, searchQuery, request.documentId());
            chunks = initialRetrieval.chunks();
            Double preRetryTopScore = initialRetrieval.topScore();
            Double postRetryTopScore = null;
            boolean retried = false;
            boolean hitAfterRetry = false;

            // step 3c - if nothing passed the threshold and retry is enabled, rephrase with synonyms and search once more
            if (chunks.isEmpty() && Boolean.TRUE.equals(ragProperties.retryEnabled())) {
                checkNotCancelled(sink);
                retried = true;
                sink.next(streamHelper.status("retrying", "Nothing found, rephrasing your question..."));

                String rephrased = llmService.rephraseForWeakRetrieval(searchQuery);
                checkNotCancelled(sink);

                VectorStoreService.RetrievalResult retryRetrieval =
                        vectorStoreService.retrieveWithScore(userId, rephrased, request.documentId());
                chunks = retryRetrieval.chunks();
                postRetryTopScore = retryRetrieval.topScore();
                hitAfterRetry = !chunks.isEmpty();
            }

            log.info("RAG retrieval complete (retried: {}, hit after retry: {}, pre-retry top score: {}, post-retry top score: {})",
                    retried, hitAfterRetry, preRetryTopScore, postRetryTopScore);

            // step 4 - emit status event to the client if relevant context is found (Found 4 relevant sections)
            if (!chunks.isEmpty()) {
                sink.next(streamHelper.status("found", "Found " + chunks.size() + " relevant sections"));
            }
            noRelevantContext = chunks.isEmpty();
        }

        checkNotCancelled(sink);
        return new PreparedChat(user, session, history, chunks, noRelevantContext);
    }

    @Override
    @Cacheable(value = "history", key = "#userId + ':' + #sessionId + ':v2'")
    public List<ChatMessageResponse> getSessionHistory(UUID userId, UUID sessionId) {
        return persistenceHelper.getSessionHistory(userId, sessionId);
    }

    @Override
    @Transactional
    @CacheEvict(value = "history", key = "#userId + ':' + #sessionId + ':v2'")
    public void deleteSession(UUID userId, UUID sessionId) {
        persistenceHelper.deleteSession(userId, sessionId);
    }

    @Override
    public Page<ChatSessionResponse> getUserSessions(UUID userId, String search, Pageable pageable) {
        return persistenceHelper.getUserSessions(userId, search, pageable);
    }

    private void checkNotCancelled(FluxSink<ServerSentEvent<String>> sink) {
        if (sink.isCancelled() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Client disconnected");
        }
    }

    private void refundIfEligible(StreamContext ctx) {
        if (ctx.counted() && ctx.refunded().compareAndSet(false, true)) {
            chatQuotaService.refundCredits(ctx.userId(), ctx.requestId(), ctx.credits());
        }
    }
}