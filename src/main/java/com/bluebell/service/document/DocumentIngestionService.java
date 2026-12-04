package com.bluebell.service.document;

import com.bluebell.config.RagProperties;
import com.bluebell.entity.Document;
import com.bluebell.entity.DocumentStatus;
import com.bluebell.repository.DocumentRepository;
import com.bluebell.service.rag.VectorStoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

// Separate bean for async document ingestion so Spring's @Async proxy intercepts calls cleanly
@Service
@RequiredArgsConstructor
@Slf4j
public class DocumentIngestionService {

    private final DocumentRepository documentRepository;
    private final VectorStoreService vectorStoreService;
    private final RagProperties ragProperties;

    @Value("${app.document-recovery.enabled:true}")
    private boolean documentRecoveryEnabled;

    // Status recovery on startup: resets rows stuck in PROCESSING to FAILED.
    // Limitation: in-memory upload bytes are lost on restart, so interrupted uploads cannot be auto-resumed.
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void recoverStuckDocumentsOnStartup() {
        if (documentRecoveryEnabled) {
            documentRepository.resetStuckProcessing();
        }
    }

    @Async
    public void processDocumentAsync(UUID documentId, UUID userId, byte[] fileBytes, String fileName) {
        log.info("Starting async processing for document {} (user {})", documentId, userId);

        try {
            // step 1 : get the document from the database and set its status to PROCESSING
            Document document = documentRepository.findById(documentId)
                    .orElseThrow(() -> new IllegalStateException("Document not found: " + documentId));
            document.setStatus(DocumentStatus.PROCESSING);
            documentRepository.save(document);

            //step 2 : extract text from the file bytes using Apache Tika
            String rawText = new Tika().parseToString(new ByteArrayInputStream(fileBytes));
            if (rawText == null || rawText.isBlank()) {
                throw new IllegalStateException("No text content extracted from file: " + fileName);
            }
            log.info("Extracted {} characters from {}", rawText.length(), fileName);

            //step 3: split the text into chunks and upsert to Upstash Vector
            List<String> chunks = chunkText(rawText);
            if (chunks.isEmpty()) {
                throw new IllegalStateException("Document produced zero chunks: " + fileName);
            }
            log.info("Split {} into {} chunks", fileName, chunks.size());

            // STEP 4: Upsert to Upstash Vector FIRST; only mark READY in Postgres after Upstash succeeds
            vectorStoreService.upsertChunks(userId, documentId, fileName, chunks);

            document.setStatus(DocumentStatus.READY);
            document.setChunkCount(chunks.size());
            documentRepository.save(document);
            log.info("Document {} ready: {} chunks stored in Upstash Vector", documentId, chunks.size());

        } catch (Exception e) {
            log.error("Failed to process document {}: {}", documentId, e.getMessage(), e);
            cleanupPartialVectors(userId, documentId);
            documentRepository.findById(documentId).ifPresent(doc -> {
                doc.setStatus(DocumentStatus.FAILED);
                String msg = e.getMessage() != null ? e.getMessage() : "Unknown ingestion error";
                doc.setErrorMessage(msg.substring(0, Math.min(msg.length(), 500)));
                documentRepository.save(doc);
            });
        }
    }

    // Splits text into overlapping chunks, preferring paragraph or sentence boundaries
    List<String> chunkText(String text) {
        int chunkSize = ragProperties.chunkSize();
        int overlap = Math.min(ragProperties.chunkOverlap(), chunkSize / 2);

        List<String> chunks = new ArrayList<>();
        int start = 0;

        while (start < text.length()) {
            int end = Math.min(start + chunkSize, text.length());

            if (end < text.length()) {
                int paragraphBreak = text.lastIndexOf("\n\n", end);
                if (paragraphBreak > start + chunkSize / 2) {
                    end = paragraphBreak;
                } else {
                    int sentenceBreak = text.lastIndexOf(". ", end);
                    if (sentenceBreak > start + chunkSize / 2) {
                        end = sentenceBreak + 1;
                    }
                }
            }

            String chunk = text.substring(start, end).trim();
            if (!chunk.isEmpty()) {
                chunks.add(chunk);
            }

            if (end >= text.length()) {
                break;
            }
            start = Math.max(end - overlap, start + 1);
        }

        return chunks;
    }

    private void cleanupPartialVectors(UUID userId, UUID documentId) {
        try {
            vectorStoreService.deleteDocument(userId, documentId);
        } catch (Exception cleanupErr) {
            log.warn("Partial Upstash cleanup failed for doc {}: {}", documentId, cleanupErr.getMessage());
        }
    }
}
