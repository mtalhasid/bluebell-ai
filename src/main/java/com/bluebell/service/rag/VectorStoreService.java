package com.bluebell.service.rag;

import com.bluebell.client.UpstashVectorClient;
import com.bluebell.config.RagProperties;
import com.bluebell.config.UpstashVectorProperties;
import com.bluebell.dto.external.UpstashQueryRequest;
import com.bluebell.dto.external.UpstashQueryResponse;
import com.bluebell.dto.external.UpstashUpsertItem;
import com.bluebell.dto.response.RetrievedChunk;
import com.bluebell.exception.AppException;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

// Upstash Vector store (namespace = userId for tenant isolation, prefix = documentId for fast deletes)
@Service
@RequiredArgsConstructor
@Slf4j
public class VectorStoreService {

    public record RetrievalResult(List<RetrievedChunk> chunks, Double topScore) {}

    private final UpstashVectorClient vectorClient;
    private final UpstashVectorProperties vectorProperties;
    private final RagProperties ragProperties;
    private final WebClient webClient;
    private final RetryRegistry retryRegistry;

    public void upsertChunks(UUID userId, UUID documentId, String fileName, List<String> chunks) {
        validateConfig();
        String namespace = userId.toString();
        String auth = authHeader();
        int batchSize = ragProperties.batchSize();
        Retry retry = vectorRetry();

        // create batches
        for (int i = 0; i < chunks.size(); i += batchSize) {
            int end = Math.min(i + batchSize, chunks.size());
            List<UpstashUpsertItem> batch = new ArrayList<>(end - i);
            for (int idx = i; idx < end; idx++) {
                batch.add(new UpstashUpsertItem(
                        documentId + ":" + idx,
                        chunks.get(idx),
                        Map.of(
                                "documentId", documentId.toString(),
                                "fileName", fileName,
                                "chunkIndex", idx
                        )
                ));
            }
            Retry.decorateRunnable(retry, () -> vectorClient.upsertData(namespace, auth, batch)).run();
        }
        log.info("Upserted {} chunks to Upstash Vector (namespace={}, doc={})", chunks.size(), namespace, documentId);
    }

    private RetrievalResult retrieve(UUID userId, String query, UUID documentId) {
        // step 1: query dense embeddings first to get top matches and their scores (ex: chunk A = 0.91, chunk B = 0.85, chunk C = 0.72)
        UpstashQueryResponse denseResponse = queryUpstash(userId, query, documentId, "DENSE");
        if (denseResponse == null || denseResponse.result() == null) {
            return new RetrievalResult(List.of(), null);
        }

        // step 2 - dense: filter out matches below the similarity threshold and store their scores (ex: chunk A = 0.91, chunk B = 0.85, chunk C = 0.72, threshold = 0.8 => keep A and B)
        List<UpstashQueryResponse.Match> denseMatches = denseResponse.result();
        Double topScore = denseMatches.stream()
                .map(UpstashQueryResponse.Match::score)
                .max(Double::compareTo)
                .orElse(null);

        // step 3 - dense: convert matches to RetrievedChunk objects, sorted by similarity (ex: chunk A = 0.91, chunk B = 0.85..)
        List<RetrievedChunk> denseChunks = denseMatches.stream()
                .filter(match -> match.data() != null)
                .map(match -> toRetrievedChunk(match, documentId, match.score()))
                .sorted((left, right) -> Double.compare(right.similarity(), left.similarity()))
                .toList();
        
        // step 4 - dense: create a map of match IDs to their scores for filtering hybrid matches later (ex: Map{chunk A = 0.91, chunk B = 0.85})
        double threshold = ragProperties.similarityThreshold();
        Map<String, Double> denseScores = new HashMap<>();
        for (UpstashQueryResponse.Match match : denseMatches) {
            if (match.data() != null && match.score() >= threshold) {
                denseScores.put(match.id(), match.score());
            }
        }
        if (denseScores.isEmpty()) {
            return new RetrievalResult(denseChunks, topScore);
        }

        // step 1 - hybrid: query hybrid embeddings to get matches that may have been missed by dense embeddings (ex: chunk A = 0.91, chunk B = 0.85, chunk C = 0.72, chunk D = 0.78)
        // hybrid combine semantic AND keyword search, so it can find matches that dense embeddings may have missed (ex: chunk D = 0.78)
        UpstashQueryResponse hybridResponse = queryUpstash(userId, query, documentId, "HYBRID");
        if (hybridResponse == null || hybridResponse.result() == null) {
            return new RetrievalResult(List.of(), topScore);
        }
        
        // step 2 - hybrid: filter out matches that are already in denseScores and convert to RetrievedChunk objects (ex: chunk D = 0.78)
        List<RetrievedChunk> hybridChunks = new ArrayList<>();
        for (UpstashQueryResponse.Match match : hybridResponse.result()) {
            Double denseScore = denseScores.get(match.id());
            if (denseScore != null && match.data() != null) {
                hybridChunks.add(toRetrievedChunk(match, documentId, denseScore));
            }
        }
        return new RetrievalResult(hybridChunks, topScore);
    }

    // Uses WebClient for HTTP DELETE with JSON body
    public void deleteDocument(UUID userId, UUID documentId) {
        validateConfig();
        String baseUrl = vectorProperties.url().replaceAll("/+$", "");
        String url = baseUrl + "/delete/" + userId;
        Retry retry = vectorRetry();

        Retry.decorateRunnable(retry, () -> webClient.method(HttpMethod.DELETE)
                .uri(url)
                .header("Authorization", authHeader())
                .bodyValue(Map.of("prefix", documentId + ":"))
                .retrieve()
                .toBodilessEntity()
                .block()).run();

        log.info("Deleted vectors with prefix {}: from Upstash namespace {}", documentId, userId);
    }


    // keeps the matches above the similarity threshold and applies relative score cutoff to avoid low-quality matches
    // (0.8 - 0.15 = 0.65) 0.15 relative score cutoff means that if the top match has a score of 0.8, then any match below 0.65 will be dropped
    public RetrievalResult retrieveWithScore(UUID userId, String query, UUID documentId) {
        RetrievalResult retrieval = retrieve(userId, query, documentId);
        double threshold = ragProperties.similarityThreshold();
        retrieval.chunks().forEach(chunk ->
                log.info("Upstash match file={} index={} denseScore={}",
                        chunk.fileName(), chunk.chunkIndex(), chunk.similarity()));
        List<RetrievedChunk> thresholdMatches = retrieval.chunks().stream()
                .filter(chunk -> chunk.similarity() >= threshold && chunk.content() != null)
                .toList();

        double filteredTopScore = thresholdMatches.stream()
                .mapToDouble(RetrievedChunk::similarity)
                .max()
                .orElse(Double.NaN);
        double cutoff = ragProperties.relativeScoreCutoff();
        List<RetrievedChunk> chunks = thresholdMatches.stream()
                .filter(chunk -> thresholdMatches.size() <= 1
                        || chunk.similarity() >= filteredTopScore - cutoff)
                .toList();
        int dropped = thresholdMatches.size() - chunks.size();
        log.info("Relative score cutoff dropped {} chunks (cutoff={}, top score={})",
                dropped, cutoff, Double.isNaN(filteredTopScore) ? null : filteredTopScore);
        log.info("Retrieved {} chunks from Upstash (threshold={}, topK={}) for user {}",
                chunks.size(), threshold, ragProperties.topK(), userId);
        return new RetrievalResult(chunks, retrieval.topScore());
    }

    private UpstashQueryResponse queryUpstash(UUID userId, String query, UUID documentId, String queryMode) {
        validateConfig();
        String namespace = userId.toString();
        String filter = documentId != null ? "documentId = '" + documentId + "'" : null;
        UpstashQueryRequest request = new UpstashQueryRequest(
                query, ragProperties.topK(), true, true, filter, queryMode);

        return Retry.decorateSupplier(vectorRetry(),
                () -> vectorClient.queryData(namespace, authHeader(), request)).get();
    }

    private RetrievedChunk toRetrievedChunk(
            UpstashQueryResponse.Match match, UUID fallbackDocId, double similarity) {
        Map<String, Object> meta = match.metadata() != null ? match.metadata() : Map.of();
        UUID docId = meta.get("documentId") != null
                ? UUID.fromString(meta.get("documentId").toString())
                : fallbackDocId;
        String fileName = meta.get("fileName") != null ? meta.get("fileName").toString() : "document";
        int chunkIndex = meta.get("chunkIndex") instanceof Number n ? n.intValue() : 0;

        return new RetrievedChunk(null, docId, fileName, chunkIndex, match.data(), similarity);
    }

    private void validateConfig() {
        if (vectorProperties.url() == null || vectorProperties.url().isBlank()
                || vectorProperties.token() == null || vectorProperties.token().isBlank()) {
            throw new AppException("Upstash Vector credentials are not configured", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private String authHeader() {
        return "Bearer " + vectorProperties.token();
    }

    private Retry vectorRetry() {
        return retryRegistry.retry("vector");
    }

    public List<RetrievedChunk> retrieveRaw(UUID userId, String query, UUID documentId) {
        return retrieve(userId, query, documentId).chunks();
    }
}