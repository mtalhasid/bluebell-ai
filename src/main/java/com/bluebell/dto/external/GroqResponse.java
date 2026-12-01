package com.bluebell.dto.external;

import java.util.List;

public record GroqResponse(List<Choice> choices) {

    public record Choice(Message message) {}

    public record Message(String role, String content) {}
}
