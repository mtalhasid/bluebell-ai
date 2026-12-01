package com.bluebell.dto.request;

import jakarta.validation.constraints.NotBlank;

public record BuilderRequest(
        @NotBlank(message = "Prompt cannot be empty")
        String prompt,

        String previousCode
) {}
