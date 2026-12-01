package com.bluebell.dto.external;

import com.fasterxml.jackson.annotation.JsonInclude;

// Request payload for Upstash Vector /query-data/{namespace}
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UpstashQueryRequest(
        String data,
        int topK,
        boolean includeData,
        boolean includeMetadata,
        String filter,
        String queryMode
) {}
