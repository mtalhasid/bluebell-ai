package com.bluebell.service.chat;

import com.bluebell.dto.external.GroqRequest;
import com.bluebell.dto.response.LlmResult;
import com.bluebell.dto.response.RetrievedChunk;
import com.bluebell.entity.ChatMessage;
import reactor.core.publisher.Flux;

import java.util.List;

public interface LlmService {

    LlmResult generateResponse(
            List<ChatMessage> history,
            String prompt,
            List<RetrievedChunk> contextChunks,
            Integer maxTokens,
            String reasoningEffort);

    Flux<String> streamResponse(
            List<ChatMessage> history,
            String prompt,
            List<RetrievedChunk> contextChunks,
            String model,
            Integer maxTokens,
            String reasoningEffort,
            String responseStyle
    );

    // Streams raw messages via WebClient SSE from Groq using a named Resilience4j instance
    Flux<String> streamResponse(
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
