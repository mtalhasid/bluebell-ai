package com.bluebell.service.chat;

import com.bluebell.dto.response.Citation;
import com.bluebell.service.llm.PromptTemplates;
import lombok.RequiredArgsConstructor;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
class ChatStreamHelper {

    private final ObjectMapper objectMapper;

    ServerSentEvent<String> status(String step, String message) {
        return sse("status", toJson(Map.of("step", step, "message", message)));
    }

    ServerSentEvent<String> meta(UUID sessionId) {
        return sse("meta", toJson(Map.of("sessionId", sessionId)));
    }

    ServerSentEvent<String> token(String text) {
        return sse("token", toJson(Map.of("text", text)));
    }

    ServerSentEvent<String> citations(List<Citation> citations) {
        return sse("citations", toJson(citations));
    }

    ServerSentEvent<String> error(String message) {
        return sse("error", toJson(Map.of("message", message)));
    }

    ServerSentEvent<String> done() {
        return sse("done", "[DONE]");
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

    static List<Citation> citationsForAnswer(String answer, List<Citation> citations) {
        return isRefusal(answer) ? List.of() : citations;
    }

    static boolean isRefusal(String answer) {
        return answer != null && PromptTemplates.REFUSAL_REPLY.equals(answer.trim());
    }

    static String fallbackTitle(String prompt) {
        String title = Arrays.stream(prompt.trim().split("\\s+"))
                .limit(5)
                .collect(Collectors.joining(" "));
        return title.isBlank() ? "Document Q&A" : title;
    }
}
