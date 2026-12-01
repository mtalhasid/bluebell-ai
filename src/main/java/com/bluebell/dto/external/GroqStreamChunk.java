package com.bluebell.dto.external;

import java.util.List;

// OpenAI-compatible SSE delta chunk from Groq streaming chat completions
public record GroqStreamChunk(List<Choice> choices) {

    public record Choice(Delta delta) {}

    public record Delta(String content) {}
}
