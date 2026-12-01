package com.bluebell.controller;

import com.bluebell.dto.response.ApiResponse;
import com.bluebell.dto.response.DocumentResponse;
import com.bluebell.service.document.DocumentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api/v1/documents")
@RequiredArgsConstructor
public class DocumentController {

    private final DocumentService documentService;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<DocumentResponse>> upload(@RequestParam("file") MultipartFile file) {
        UUID userId = getAuthenticatedUserId();
        log.info("Document upload request from user {}: {}", userId, file.getOriginalFilename());
        DocumentResponse data = documentService.upload(userId, file);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(success(HttpStatus.ACCEPTED, data, "Document accepted for processing"));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<Page<DocumentResponse>>> listDocuments(
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        UUID userId = getAuthenticatedUserId();
        Page<DocumentResponse> data = documentService.getUserDocuments(userId, pageable);
        return ResponseEntity.ok(success(HttpStatus.OK, data, "Documents fetched"));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<DocumentResponse>> getDocument(@PathVariable UUID id) {
        UUID userId = getAuthenticatedUserId();
        DocumentResponse data = documentService.getDocument(userId, id);
        return ResponseEntity.ok(success(HttpStatus.OK, data, "Document fetched"));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteDocument(@PathVariable UUID id) {
        UUID userId = getAuthenticatedUserId();
        documentService.deleteDocument(userId, id);
        return ResponseEntity.ok(success(HttpStatus.OK, null, "Document deleted"));
    }

    private UUID getAuthenticatedUserId() {
        return (UUID) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
    }

    private static <T> ApiResponse<T> success(HttpStatus status, T data, String message) {
        return ApiResponse.<T>builder()
                .success(true)
                .statusCode(status.value())
                .message(message)
                .data(data)
                .build();
    }
}
