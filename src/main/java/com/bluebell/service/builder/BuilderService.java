package com.bluebell.service.builder;

import com.bluebell.dto.request.BuilderRequest;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import java.util.UUID;

public interface BuilderService {

    Flux<ServerSentEvent<String>> streamUi(UUID userId, BuilderRequest request);
}
