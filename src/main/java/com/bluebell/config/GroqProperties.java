package com.bluebell.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "groq")
public record GroqProperties(
        String apiKey,
        String model,
        String rewriteReasoningEffort,
        String builderModel,
        Integer builderMaxTokens,
        String builderReasoningEffort,
        Integer builderMaxPromptLength,
        Integer builderMaxPreviousCodeLength,
        Integer chatMaxTokens,
        String chatReasoningEffort
) {
    public GroqProperties {
        if (rewriteReasoningEffort == null || rewriteReasoningEffort.isBlank()) {
            rewriteReasoningEffort = "low";
        }
        if (chatMaxTokens == null || chatMaxTokens <= 0) {
            chatMaxTokens = 1500;
        }
        if (chatReasoningEffort == null || chatReasoningEffort.isBlank()) {
            chatReasoningEffort = "low";
        }
        if (builderMaxTokens == null || builderMaxTokens <= 0) {
            builderMaxTokens = 3500;
        }
        if (builderMaxPromptLength == null || builderMaxPromptLength <= 0) {
            builderMaxPromptLength = 2000;
        }
        if (builderMaxPreviousCodeLength == null || builderMaxPreviousCodeLength <= 0) {
            builderMaxPreviousCodeLength = 15000;
        }
    }
}
