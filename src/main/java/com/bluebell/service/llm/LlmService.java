package com.bluebell.service.llm;

import com.bluebell.dto.external.GroqRequest;
import com.bluebell.entity.ChatMessage;
import reactor.core.publisher.Flux;

import java.util.List;

public interface LlmService {

    // Streams chat/builder messages via WebClient SSE from Groq using a named Resilience4j instance
    Flux<String> stream(
            List<GroqRequest.Message> messages,
            String model,
            Integer maxTokens,
            String reasoningEffort,
            String resilienceName
    );

    // Rewrites a follow-up question into a standalone search query using recent history
    String rewriteQuery(List<ChatMessage> history, String prompt);

    // Rephrases a query with synonyms and textbook terminology after weak retrieval
    String rephraseForWeakRetrieval(String query);

    // Evaluation-only variant with a bounded completion for token-budget pacing
    String rephraseForEvaluation(String query, int maxTokens);
}
