package com.bluebell.dto.external;

import java.util.List;
import java.util.Map;

// Response from Upstash Vector /query-data/{namespace}
public record UpstashQueryResponse(List<Match> result) {

    public record Match(
            String id,
            double score,
            String data,
            Map<String, Object> metadata
    ) {}
}
