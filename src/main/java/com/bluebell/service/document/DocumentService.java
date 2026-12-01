package com.bluebell.service.document;

import com.bluebell.dto.response.DocumentResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

public interface DocumentService {

    // Accept upload, persist metadata, return immediately
    DocumentResponse upload(UUID userId, MultipartFile file);
    DocumentResponse getDocument(UUID userId, UUID documentId);
    Page<DocumentResponse> getUserDocuments(UUID userId, Pageable pageable);
    void deleteDocument(UUID userId, UUID documentId);
}
