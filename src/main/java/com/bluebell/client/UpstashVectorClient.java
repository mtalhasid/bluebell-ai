package com.bluebell.client;

import com.bluebell.dto.external.UpstashQueryRequest;
import com.bluebell.dto.external.UpstashQueryResponse;
import com.bluebell.dto.external.UpstashUpsertItem;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;

import java.util.List;

// Declarative HTTP client for Upstash Vector REST API (hosted embeddings + hybrid search)
@HttpExchange
public interface UpstashVectorClient {

    @PostExchange("/upsert-data/{namespace}")
    void upsertData(
            @PathVariable("namespace") String namespace,
            @RequestHeader("Authorization") String authorization,
            @RequestBody List<UpstashUpsertItem> items
    );

    @PostExchange("/query-data/{namespace}")
    UpstashQueryResponse queryData(
            @PathVariable("namespace") String namespace,
            @RequestHeader("Authorization") String authorization,
            @RequestBody UpstashQueryRequest request
    );
}
