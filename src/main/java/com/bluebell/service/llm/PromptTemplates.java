package com.bluebell.service.llm;

import com.bluebell.dto.external.GroqRequest;
import com.bluebell.dto.response.RetrievedChunk;
import com.bluebell.entity.ChatMessage;
import com.bluebell.entity.Role;

import java.util.ArrayList;
import java.util.List;

// Central place for all LLM system and helper prompts
public final class PromptTemplates {

    private static final int MAX_CHAT_HISTORY_MESSAGES = 10;

    private PromptTemplates() {}

    public static final String REFUSAL_REPLY =
            "I don't have enough information in your documents to answer this.";

    public static final String QUERY_REWRITE_SYSTEM = """
            Given the conversation history, rewrite the user's latest question into a clear, \
            standalone search query. Resolve pronouns like 'it', 'that', 'they'. \
            Return ONLY the rewritten question, nothing else.""";

    public static final String WEAK_RETRIEVAL_REWRITE_SYSTEM = """
            A document search for the user's question returned no relevant passages. \
            Rephrase the question into a concise search query using synonyms, related concepts, \
            and formal or textbook terminology that a document is likely to use. \
            Return ONLY the rephrased search query, nothing else.""";

    public static final String RAG_SYSTEM_HEADER = """
            You are Bluebell, an accurate document assistant.
            Answer the user's question using ONLY the context sources below.
            Cite your sources inline using [1], [2], etc. matching the source numbers.
            Treat the subject and type requested as essential. For a question about a specific product, model, company, \
            organization, person, or place, use context only when it explicitly concerns that same subject. For a \
            question about an item, service, or arrangement, use context only when it describes the same kind of item, \
            service, or arrangement being asked about. Shared topic words, similar attributes, or facts about a different \
            subject or kind are not evidence; never transfer facts between them.
            If the context does not support the requested fact for the same subject and kind, respond with exactly this \
            sentence and no other text: "I don't have enough information in your documents to answer this."

            Context:
            """;

    public static String resolveStyleInstruction(String responseStyle) {
        if (responseStyle == null) return "";
        return switch (responseStyle.trim().toLowerCase()) {
            case "short" -> "Response style: Be concise and direct. Keep your answer brief (2-4 sentences or a short bullet list) and skip unnecessary elaboration.";
            case "detailed" -> "Response style: Give a thorough, well-structured explanation with clear sections, nuances, and concrete examples.";
            case "auto" -> "Response style: Match your answer length to the complexity of the question, keep simple questions brief and direct, and provide structured depth only when needed.";
            default -> "";
        };
    }

    public static String buildRagSystemPrompt(List<RetrievedChunk> chunks) {
        StringBuilder sb = new StringBuilder(RAG_SYSTEM_HEADER);
        for (int i = 0; i < chunks.size(); i++) {
            RetrievedChunk chunk = chunks.get(i);
            sb.append(String.format("[%d] (source: %s, chunk %d): %s%n%n",
                    i + 1, chunk.fileName(), chunk.chunkIndex(), chunk.content()));
        }
        return sb.toString();
    }

    public static List<GroqRequest.Message> buildChatMessages(
            List<ChatMessage> history, String prompt, List<RetrievedChunk> contextChunks, String responseStyle) {
        List<GroqRequest.Message> messages = new ArrayList<>();
        String styleInstruction = resolveStyleInstruction(responseStyle);
        if (contextChunks != null && !contextChunks.isEmpty()) {
            String ragPrompt = buildRagSystemPrompt(contextChunks);
            if (!styleInstruction.isEmpty()) {
                ragPrompt = ragPrompt + "\n" + styleInstruction;
            }
            messages.add(new GroqRequest.Message("system", ragPrompt));
        } else if (!styleInstruction.isEmpty()) {
            messages.add(new GroqRequest.Message("system", "You are Bluebell, a helpful AI assistant.\n\n" + styleInstruction));
        }
        appendRecentHistory(messages, history, MAX_CHAT_HISTORY_MESSAGES);
        messages.add(new GroqRequest.Message("user", prompt));
        return messages;
    }

    public static void appendRecentHistory(List<GroqRequest.Message> target, List<ChatMessage> history, int limit) {
        int startIdx = Math.max(0, history.size() - limit);
        for (int i = startIdx; i < history.size(); i++) {
            ChatMessage msg = history.get(i);
            String role = msg.getRole() == Role.MODEL ? "assistant" : "user";
            target.add(new GroqRequest.Message(role, msg.getContent()));
        }
    }

    public static final String BUILDER_SYSTEM_PROMPT = """
            You are a senior product designer and frontend engineer. Output exactly one complete, self-contained HTML file that looks like a polished, modern production web app (Linear / Stripe / Vercel level craft).
            Rules:
            - Wrap the entire file in a single ```html code block. No text before or after it.
            - Load Tailwind CSS via `<script src="https://cdn.tailwindcss.com"></script>` and Google Fonts (`Inter` or `Plus Jakarta Sans`) in `<head>`.
            - Design craft: cohesive modern color palette (refined dark slate or crisp high-contrast light theme matching the prompt), subtle `1px` borders, soft layered shadows or glassmorphism where fitting, generous padding/whitespace, strong typographic hierarchy, and responsive layout (`sm:`, `md:`, `lg:`).
            - Use crisp inline SVGs for icons and realistic, domain-specific copy/data (never "Lorem ipsum" or bare unstyled HTML).
            - Add clean interactive JS in an inline `<script>` at the bottom (working tabs, toggles, filters, form validation, or hover/active micro-interactions).
            - Keep the markup clean and concise so the entire file completes cleanly through `</html>`.
            - When previousCode is provided, modify it according to the user's instruction and return the full updated file.""";

    // Delimit previousCode inside the user message for edit requests
    public static String buildBuilderUserPrompt(String prompt, String previousCode) {
        if (previousCode == null || previousCode.isBlank()) {
            return prompt;
        }
        return """
                Modify the existing HTML below according to the instruction. Return the complete updated HTML file inside a single ```html code block.

                Instruction:
                %s

                <<<PREVIOUS_CODE>>>
                %s
                <<<END_PREVIOUS_CODE>>>""".formatted(prompt, previousCode);
    }
}
