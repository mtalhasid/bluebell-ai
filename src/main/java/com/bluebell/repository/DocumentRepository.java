package com.bluebell.repository;

import com.bluebell.entity.Document;
import com.bluebell.entity.DocumentStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface DocumentRepository extends JpaRepository<Document, UUID> {

    Page<Document> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

    Optional<Document> findByIdAndUserId(UUID id, UUID userId);

    boolean existsByUserIdAndStatus(UUID userId, DocumentStatus status);

    @Modifying
    @Query("UPDATE Document d SET d.status = 'FAILED', d.errorMessage = 'Interrupted by server restart' WHERE d.status = 'PROCESSING'")
    void resetStuckProcessing();
}
