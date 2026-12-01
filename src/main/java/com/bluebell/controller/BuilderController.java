package com.bluebell.controller;

import com.bluebell.dto.request.BuilderRequest;
import com.bluebell.service.builder.BuilderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api/builder")
@RequiredArgsConstructor
public class BuilderController {

    private final BuilderService builderService;

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> streamUi(@Valid @RequestBody BuilderRequest request) {
        UUID userId = getAuthenticatedUserId();
        boolean isEdit = request.previousCode() != null && !request.previousCode().isBlank();
        int previousLen = request.previousCode() != null ? request.previousCode().length() : 0;
        log.info("UI builder stream request user={}, edit={}, promptLen={}, prevCodeLen={}",
                userId, isEdit, request.prompt().length(), previousLen);
        return builderService.streamUi(userId, request);
    }

    private UUID getAuthenticatedUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return (UUID) authentication.getPrincipal();
    }
}
