package com.bluebell.service.document;

import com.bluebell.dto.response.DocumentResponse;
import com.bluebell.entity.Document;
import com.bluebell.entity.DocumentStatus;
import com.bluebell.entity.User;
import com.bluebell.exception.AppException;
import com.bluebell.repository.DocumentRepository;
import com.bluebell.repository.UserRepository;
import com.bluebell.service.rag.VectorStoreService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class DocumentServiceImpl implements DocumentService {

    private final DocumentRepository documentRepository;
    private final UserRepository userRepository;
    private final DocumentIngestionService ingestionService;
    private final VectorStoreService vectorStoreService;

    @Override
    public DocumentResponse upload(UUID userId, MultipartFile file) {
        if (file.isEmpty()) {
            throw new AppException("Uploaded file is empty", HttpStatus.BAD_REQUEST);
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new AppException("User not found", HttpStatus.NOT_FOUND));

        // Read bytes synchronously BEFORE returning - MultipartFile temp storage is cleaned up after the request
        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (IOException e) {
            throw new AppException("Failed to read uploaded file", HttpStatus.BAD_REQUEST);
        }

        String fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "document";

        Document document = documentRepository.save(Document.builder()
                .user(user)
                .fileName(fileName)
                .contentType(file.getContentType())
                .status(DocumentStatus.PENDING)
                .build());

        // Cross-bean call after DB save commits so the async worker sees the persisted Document
        ingestionService.processDocumentAsync(document.getId(), userId, fileBytes, fileName);

        return toResponse(document);
    }

    @Override
    public DocumentResponse getDocument(UUID userId, UUID documentId) {
        Document document = documentRepository.findByIdAndUserId(documentId, userId)
                .orElseThrow(() -> new AppException("Document not found", HttpStatus.NOT_FOUND));
        return toResponse(document);
    }

    @Override
    public Page<DocumentResponse> getUserDocuments(UUID userId, Pageable pageable) {
        return documentRepository.findByUserIdOrderByCreatedAtDesc(userId, pageable)
                .map(this::toResponse);
    }

    @Override
    @Transactional
    public void deleteDocument(UUID userId, UUID documentId) {
        Document document = documentRepository.findByIdAndUserId(documentId, userId)
                .orElseThrow(() -> new AppException("Document not found", HttpStatus.NOT_FOUND));
        // Delete from Upstash Vector FIRST so Postgres keeps the row if Upstash fails (safe retry)
        vectorStoreService.deleteDocument(userId, documentId);
        documentRepository.delete(document);
    }

    private DocumentResponse toResponse(Document doc) {
        return new DocumentResponse(
                doc.getId(),
                doc.getFileName(),
                doc.getContentType(),
                doc.getStatus(),
                doc.getChunkCount(),
                doc.getErrorMessage(),
                doc.getCreatedAt()
        );
    }
}
