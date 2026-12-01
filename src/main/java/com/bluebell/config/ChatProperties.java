package com.bluebell.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "chat")
public record ChatProperties(int dailyLimit) {
    public ChatProperties {
        if (dailyLimit <= 0) {
            throw new IllegalArgumentException("chat.daily-limit must be greater than zero");
        }
    }
}
