package com.bluebell.dto.external;

import java.util.Map;

// Single text chunk payload for Upstash Vector /upsert-data/{namespace}
public record UpstashUpsertItem(
        String id,
        String data,
        Map<String, Object> metadata
) {}
/**{
  "id": "abc-123:4",
  "data": "Spring Boot simplifies...",
  "metadata": {
    "documentId": "abc-123",
    "fileName": "notes.pdf",
    "chunkIndex": 4
  }
} */