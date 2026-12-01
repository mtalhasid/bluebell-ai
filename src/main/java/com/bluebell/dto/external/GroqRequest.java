package com.bluebell.dto.external;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

// OpenAI-compatible request body for Groq chat completions
@JsonInclude(JsonInclude.Include.NON_NULL)
public record GroqRequest(
        String model,
        List<Message> messages,
        Double temperature,
        Boolean stream,
        @JsonProperty("max_tokens") Integer maxTokens,
        @JsonProperty("reasoning_effort") String reasoningEffort
) {
    public GroqRequest(String model, List<Message> messages, Double temperature) {
        this(model, messages, temperature, null, null, null);
    }

    public record Message(String role, String content) {}
}
