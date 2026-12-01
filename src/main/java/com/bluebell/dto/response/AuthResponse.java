package com.bluebell.dto.response;

public record AuthResponse(
        String accessToken,
        String refreshToken
) {
}