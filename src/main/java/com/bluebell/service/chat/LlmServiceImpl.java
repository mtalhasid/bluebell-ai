package com.bluebell.service.chat;

import com.bluebell.client.GroqClient;
import com.bluebell.config.GroqProperties;
import com.bluebell.config.RagProperties;
import com.bluebell.dto.external.GroqRequest;
import com.bluebell.dto.external.GroqResponse;
import com.bluebell.dto.external.GroqStreamChunk;
import com.bluebell.dto.response.LlmResult;
import com.bluebell.dto.response.RetrievedChunk;
import com.bluebell.entity.ChatMessage;
import com.bluebell.entity.Role;
import com.bluebell.exception.AppException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@RequiredArgsConstructor
@Slf4j
public class LlmServiceImpl implements LlmService {

    private static final int MAX_HISTORY_MESSAGES = 10;
    private static final int MAX_REWRITE_MESSAGES = 6;
    private static final String GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions";

    private final GroqClient groqClient;
    private final GroqProperties groqProperties;
    private final RagProperties ragProperties;
    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final RetryRegistry retryRegistry;
    private final CircuitBreakerRegistry circuitBreakerRegistry;

    @Override
    @Retry(name = "ai")
    @CircuitBreaker(name = "ai", fallbackMethod = "fallback")
    public LlmResult generateResponse(
            List<ChatMessage> history,
            String prompt,
            List<RetrievedChunk> contextChunks,
            Integer maxTokens,
            String reasoningEffort) {
        validateApiKey();
        boolean isFirst = history.isEmpty();

        List<GroqRequest.Message> messages = buildChatMessages(history, prompt, contextChunks, isFirst, null);
        String text = callGroq(messages, 0.3, maxTokens, reasoningEffort, null);
        return isFirst ? parseFirstResponse(text) : new LlmResult(null, text);
    }

    @Override
    public Flux<String> streamResponse(
            List<ChatMessage> history,
            String prompt,
            List<RetrievedChunk> contextChunks,
            String model,
            Integer maxTokens,
            String reasoningEffort,
            String responseStyle) {
        List<GroqRequest.Message> messages = buildChatMessages(history, prompt, contextChunks, false, responseStyle);
        return streamResponse(messages, model, maxTokens, reasoningEffort, "ai");
    }

    @Override
    public Flux<String> streamResponse(
            List<GroqRequest.Message> messages,
            String model,
            Integer maxTokens,
            String reasoningEffort,
            String resilienceName) {
        validateApiKey();
        GroqRequest request = new GroqRequest(model, messages, 0.3, true, maxTokens, reasoningEffort);

        return Flux.defer(() -> {
            io.github.resilience4j.circuitbreaker.CircuitBreaker cb =
                    circuitBreakerRegistry.circuitBreaker(resilienceName);
            if (!cb.tryAcquirePermission()) {
                return Flux.error(CallNotPermittedException.createCallNotPermittedException(cb));
            }

            long start = cb.getCurrentTimestamp();
            // Prevent mid-stream retries from duplicating already-emitted tokens
            AtomicBoolean firstTokenEmitted = new AtomicBoolean(false);
            RetryConfig retryConfig = retryRegistry.retry(resilienceName).getRetryConfig();
            int maxRetries = Math.max(0, retryConfig.getMaxAttempts() - 1);
            Duration waitDuration = resolveWaitDuration(retryConfig);

            return webClient.post()
                    .uri(GROQ_CHAT_URL)
                    .header("Authorization", "Bearer " + groqProperties.apiKey())
                    .bodyValue(request)
                    .retrieve()
                    .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                    .mapNotNull(ServerSentEvent::data)
                    .takeWhile(data -> !"[DONE]".equals(data.trim()))
                    .mapNotNull(this::extractStreamToken)
                    .filter(token -> !token.isEmpty())
                    .doOnNext(token -> firstTokenEmitted.set(true))
                    .retryWhen(reactor.util.retry.Retry.backoff(maxRetries, waitDuration)
                            .filter(err -> !firstTokenEmitted.get()
                                    && retryConfig.getExceptionPredicate().test(err))
                            .onRetryExhaustedThrow((spec, signal) -> signal.failure()))
                    .doOnComplete(() -> cb.onSuccess(cb.getCurrentTimestamp() - start, cb.getTimestampUnit()))
                    .doOnError(err -> cb.onError(cb.getCurrentTimestamp() - start, cb.getTimestampUnit(), err));
        });
    }

    private Duration resolveWaitDuration(RetryConfig retryConfig) {
        try {
            Long millis = retryConfig.getIntervalBiFunction().apply(1, null);
            if (millis != null && millis > 0) {
                return Duration.ofMillis(millis);
            }
        } catch (Exception ignored) {
            // Fall back if interval function requires an Either failure instance
        }
        return Duration.ofSeconds(2);
    }

    @Override
    public String rewriteQuery(List<ChatMessage> history, String prompt) {
        if (history.isEmpty()) {
            return prompt;
        }
        try {
            validateApiKey();
            List<GroqRequest.Message> messages = new ArrayList<>();
            messages.add(new GroqRequest.Message("system", PromptTemplates.QUERY_REWRITE_SYSTEM));
            appendRecentHistory(messages, history, MAX_REWRITE_MESSAGES);
            messages.add(new GroqRequest.Message("user", prompt));

            String rewritten = callGroq(
                    messages, 0.0, null, groqProperties.rewriteReasoningEffort(), ragProperties.rewriteTimeoutMs());
            return rewritten.isBlank() ? prompt : rewritten;
        } catch (Exception e) {
            log.warn("Query rewrite failed or timed out, falling back to original prompt: {}", e.getMessage());
            return prompt;
        }
    }

    @Override
    public String rephraseForWeakRetrieval(String query) {
        try {
            validateApiKey();
            List<GroqRequest.Message> messages = List.of(
                    new GroqRequest.Message("system", PromptTemplates.WEAK_RETRIEVAL_REWRITE_SYSTEM),
                    new GroqRequest.Message("user", query)
            );

            String rephrased = callGroq(
                    messages, 0.0, null, groqProperties.rewriteReasoningEffort(), ragProperties.rewriteTimeoutMs());
            return rephrased.isBlank() ? query : rephrased;
        } catch (Exception e) {
            log.warn("Weak-retrieval rephrase failed or timed out, falling back to original query: {}", e.getMessage());
            return query;
        }
    }

    @Override
    public String rephraseForEvaluation(String query, int maxTokens) {
        validateApiKey();
        List<GroqRequest.Message> messages = List.of(
                new GroqRequest.Message("system", PromptTemplates.WEAK_RETRIEVAL_REWRITE_SYSTEM),
                new GroqRequest.Message("user", query)
        );
        String rephrased = callGroq(
                messages, 0.0, maxTokens, groqProperties.rewriteReasoningEffort(), ragProperties.rewriteTimeoutMs());
        return rephrased.isBlank() ? query : rephrased;
    }

    public LlmResult fallback(
            List<ChatMessage> history,
            String prompt,
            List<RetrievedChunk> contextChunks,
            Integer maxTokens,
            String reasoningEffort,
            Throwable t) {
        log.error("Groq API unavailable while generating a response", t);
        throw new AppException(
                "AI service is temporarily unavailable. Please try again.",
                HttpStatus.SERVICE_UNAVAILABLE
        );
    }

    private List<GroqRequest.Message> buildChatMessages(
            List<ChatMessage> history, String prompt, List<RetrievedChunk> contextChunks, boolean askForTitleJson, String responseStyle) {
        List<GroqRequest.Message> messages = new ArrayList<>();
        String styleInstruction = PromptTemplates.resolveStyleInstruction(responseStyle);
        if (contextChunks != null && !contextChunks.isEmpty()) {
            String ragPrompt = PromptTemplates.buildRagSystemPrompt(contextChunks);
            if (!styleInstruction.isEmpty()) {
                ragPrompt = ragPrompt + "\n" + styleInstruction;
            }
            messages.add(new GroqRequest.Message("system", ragPrompt));
        } else if (!styleInstruction.isEmpty()) {
            messages.add(new GroqRequest.Message("system", "You are Bluebell, a helpful AI assistant.\n\n" + styleInstruction));
        }
        appendRecentHistory(messages, history, MAX_HISTORY_MESSAGES);

        String userPrompt = askForTitleJson ? prompt + PromptTemplates.FIRST_TURN_JSON_SUFFIX : prompt;
        messages.add(new GroqRequest.Message("user", userPrompt));
        return messages;
    }

    private void appendRecentHistory(List<GroqRequest.Message> target, List<ChatMessage> history, int limit) {
        int startIdx = Math.max(0, history.size() - limit);
        for (int i = startIdx; i < history.size(); i++) {
            ChatMessage msg = history.get(i);
            String role = msg.getRole() == Role.MODEL ? "assistant" : "user";
            target.add(new GroqRequest.Message(role, msg.getContent()));
        }
    }

    private String callGroq(
            List<GroqRequest.Message> messages,
            double temperature,
            Integer maxTokens,
            String reasoningEffort,
            Integer timeoutMs) {
        GroqRequest request = new GroqRequest(
                groqProperties.model(), messages, temperature, null, maxTokens, reasoningEffort);
        GroqResponse response;
        if (timeoutMs == null) {
            response = groqClient.chat("Bearer " + groqProperties.apiKey(), request);
        } else {
            response = webClient.post()
                    .uri(GROQ_CHAT_URL)
                    .header("Authorization", "Bearer " + groqProperties.apiKey())
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(GroqResponse.class)
                    .block(Duration.ofMillis(timeoutMs));
        }

        if (response == null || response.choices() == null || response.choices().isEmpty()) {
            throw new IllegalStateException("Empty response from Groq API");
        }
        return response.choices().getFirst().message().content().trim();
    }

    private String extractStreamToken(String data) {
        if (data.isBlank()) {
            return "";
        }
        try {
            GroqStreamChunk chunk = objectMapper.readValue(data, GroqStreamChunk.class);
            if (chunk.choices() == null || chunk.choices().isEmpty()) {
                return "";
            }
            GroqStreamChunk.Delta delta = chunk.choices().getFirst().delta();
            return (delta != null && delta.content() != null) ? delta.content() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private LlmResult parseFirstResponse(String text) {
        try {
            String cleaned = text.replaceAll("```json|```", "").trim();
            return objectMapper.readValue(cleaned, LlmResult.class);
        } catch (Exception e) {
            log.warn("Failed to parse JSON title from Groq, using default title");
            return new LlmResult("Chat Session", text);
        }
    }

    private void validateApiKey() {
        if (groqProperties.apiKey() == null || groqProperties.apiKey().isBlank()) {
            throw new AppException("GROQ_API_KEY is not configured", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
