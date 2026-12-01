package com.bluebell.client;

import com.bluebell.dto.external.GroqRequest;
import com.bluebell.dto.external.GroqResponse;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;


@HttpExchange("/openai/v1")
public interface GroqClient {

    @PostExchange("/chat/completions")
    GroqResponse chat(
            @RequestHeader("Authorization") String authorization,
            @RequestBody GroqRequest request
    );
}
