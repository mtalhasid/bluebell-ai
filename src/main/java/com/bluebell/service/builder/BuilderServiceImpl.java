package com.bluebell.service.builder;

import com.bluebell.config.GroqProperties;
import com.bluebell.dto.external.GroqRequest;
import com.bluebell.dto.request.BuilderRequest;
import com.bluebell.exception.AppException;
import com.bluebell.service.chat.LlmService;
import com.bluebell.service.chat.PromptTemplates;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class BuilderServiceImpl implements BuilderService {

    private final LlmService llmService;
    private final GroqProperties groqProperties;
    private final ObjectMapper objectMapper;

    @Override
    public Flux<ServerSentEvent<String>> streamUi(UUID userId, BuilderRequest request) {
        String prompt = request.prompt().trim();
        validateLengths(prompt, request.previousCode());

        List<GroqRequest.Message> messages = List.of(
                new GroqRequest.Message("system", PromptTemplates.BUILDER_SYSTEM_PROMPT),
                new GroqRequest.Message("user", PromptTemplates.buildBuilderUserPrompt(prompt, request.previousCode()))
        );

        String model = (groqProperties.builderModel() != null && !groqProperties.builderModel().isBlank())
                ? groqProperties.builderModel()
                : groqProperties.model();
        String reasoningEffort = (groqProperties.builderReasoningEffort() != null
                && !groqProperties.builderReasoningEffort().isBlank())
                ? groqProperties.builderReasoningEffort()
                : null;

        return Flux.defer(() -> llmService
                .streamResponse(messages, model, groqProperties.builderMaxTokens(), reasoningEffort, "builder")
                .map(token -> sse("token", toJson(Map.of("text", token))))
                .concatWith(Flux.just(sse("done", "[DONE]")))
                .onErrorResume(err -> {
                    log.error("Builder SSE stream error for user {}: {}", userId, err.getMessage());
                    return Flux.just(sse("error", toJson(Map.of("message", mapStreamError(err)))));
                }));
    }

    private void validateLengths(String prompt, String previousCode) {
        int maxPrompt = groqProperties.builderMaxPromptLength();
        if (prompt.length() > maxPrompt) {
            throw new AppException(
                    "Prompt exceeds maximum length of " + maxPrompt + " characters",
                    HttpStatus.BAD_REQUEST
            );
        }

        int maxPrev = groqProperties.builderMaxPreviousCodeLength();
        if (previousCode != null && previousCode.length() > maxPrev) {
            throw new AppException(
                    "previousCode exceeds maximum length of " + maxPrev + " characters",
                    HttpStatus.BAD_REQUEST
            );
        }
    }

    private String mapStreamError(Throwable err) {
        if (err instanceof WebClientResponseException.TooManyRequests) {
            return "AI rate limit reached (429). Please wait a moment and try again.";
        }
        if (err instanceof CallNotPermittedException) {
            return "UI Builder AI service is temporarily paused after repeated errors. Please try again shortly.";
        }
        if (err instanceof WebClientResponseException responseEx) {
            return "AI model error (" + responseEx.getStatusCode().value() + "). Please try again.";
        }
        return "AI service temporarily unavailable";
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
}
