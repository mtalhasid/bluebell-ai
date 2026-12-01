package com.bluebell.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

// Type-safe configuration for Upstash Vector REST API
@ConfigurationProperties(prefix = "upstash.vector")
public record UpstashVectorProperties(
        String url,
        String token
) {}
