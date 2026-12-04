package com.bluebell.service.llm;

import com.bluebell.config.GroqProperties;
import com.bluebell.config.RagProperties;
import com.bluebell.dto.external.GroqRequest;
import com.bluebell.dto.external.GroqResponse;
import com.bluebell.dto.external.GroqStreamChunk;
import com.bluebell.entity.ChatMessage;
import com.bluebell.exception.AppException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@RequiredArgsConstructor
@Slf4j
public class LlmServiceImpl implements LlmService {

    private static final int MAX_REWRITE_MESSAGES = 6;
    private static final String GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions";

    private final GroqProperties groqProperties;
    private final RagProperties ragProperties;
    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final RetryRegistry retryRegistry;
    private final CircuitBreakerRegistry circuitBreakerRegistry;

    @Override
    public Flux<String> stream(
            List<GroqRequest.Message> messages,
            String model,
            Integer maxTokens,
            String reasoningEffort,
            String resilienceName) {
        // step 1 - validate API key and prepare streaming Groq request
        validateApiKey();
        GroqRequest request = new GroqRequest(model, messages, 0.3, true, maxTokens, reasoningEffort);

        return Flux.defer(() -> {
            // step 2 - acquire Resilience4j circuit breaker permission ("ai" for chat, "builder" for UI builder)
            CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(resilienceName);
            if (!cb.tryAcquirePermission()) {
                return Flux.error(CallNotPermittedException.createCallNotPermittedException(cb));
            }

            long start = cb.getCurrentTimestamp();
            // Prevent mid-stream retries from duplicating already-emitted tokens
            AtomicBoolean firstTokenEmitted = new AtomicBoolean(false);
            // Ensure exactly one circuit-breaker outcome/release across complete, error, and cancel
            AtomicBoolean outcomeRecorded = new AtomicBoolean(false);
            RetryConfig retryConfig = retryRegistry.retry(resilienceName).getRetryConfig();
            int maxRetries = Math.max(0, retryConfig.getMaxAttempts() - 1);
            Duration waitDuration = resolveWaitDuration(retryConfig);

            // step 3 - call Groq SSE endpoint, extract text tokens, and retry only if no token was emitted yet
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
                    // step 4 - record circuit breaker success/failure or release permit if client cancels mid-stream
                    .doOnComplete(() -> {
                        if (outcomeRecorded.compareAndSet(false, true)) {
                            cb.onSuccess(cb.getCurrentTimestamp() - start, cb.getTimestampUnit());
                        }
                    })
                    .doOnError(err -> {
                        if (outcomeRecorded.compareAndSet(false, true)) {
                            cb.onError(cb.getCurrentTimestamp() - start, cb.getTimestampUnit(), err);
                        }
                    })
                    .doOnCancel(() -> {
                        if (outcomeRecorded.compareAndSet(false, true)) {
                            cb.releasePermission();
                        }
                    });
        });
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
            PromptTemplates.appendRecentHistory(messages, history, MAX_REWRITE_MESSAGES);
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
            return sendRephraseRequest(query, null);
        } catch (Exception e) {
            log.warn("Weak-retrieval rephrase failed or timed out, falling back to original query: {}", e.getMessage());
            return query;
        }
    }

    @Override
    public String rephraseForEvaluation(String query, int maxTokens) {
        return sendRephraseRequest(query, maxTokens);
    }

    private String sendRephraseRequest(String query, Integer maxTokens) {
        validateApiKey();
        List<GroqRequest.Message> messages = List.of(
                new GroqRequest.Message("system", PromptTemplates.WEAK_RETRIEVAL_REWRITE_SYSTEM),
                new GroqRequest.Message("user", query)
        );
        String rephrased = callGroq(
                messages, 0.0, maxTokens, groqProperties.rewriteReasoningEffort(), ragProperties.rewriteTimeoutMs());
        return rephrased.isBlank() ? query : rephrased;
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

    private String callGroq(
            List<GroqRequest.Message> messages,
            double temperature,
            Integer maxTokens,
            String reasoningEffort,
            Integer timeoutMs) {
        GroqRequest request = new GroqRequest(
                groqProperties.model(), messages, temperature, null, maxTokens, reasoningEffort);
        Mono<GroqResponse> call = webClient.post()
                .uri(GROQ_CHAT_URL)
                .header("Authorization", "Bearer " + groqProperties.apiKey())
                .bodyValue(request)
                .retrieve()
                .bodyToMono(GroqResponse.class);
        GroqResponse response = (timeoutMs != null)
                ? call.block(Duration.ofMillis(timeoutMs))
                : call.block();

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

    private void validateApiKey() {
        if (groqProperties.apiKey() == null || groqProperties.apiKey().isBlank()) {
            throw new AppException("GROQ_API_KEY is not configured", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}