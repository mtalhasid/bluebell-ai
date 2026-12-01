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
        String auth = "Bearer " + vectorProperties.token();
        int batchSize = ragProperties.batchSize();
        Retry retry = retryRegistry.retry("vector");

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

    public List<RetrievedChunk> retrieveRaw(UUID userId, String query, UUID documentId) {
        return retrieve(userId, query, documentId).chunks();
    }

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

    // Uses WebClient for HTTP DELETE with JSON body (prefix delete avoids scanning)
    public void deleteDocument(UUID userId, UUID documentId) {
        validateConfig();
        String baseUrl = vectorProperties.url().replaceAll("/+$", "");
        String url = baseUrl + "/delete/" + userId;
        Retry retry = retryRegistry.retry("vector");

        Retry.decorateRunnable(retry, () -> webClient.method(HttpMethod.DELETE)
                .uri(url)
                .header("Authorization", "Bearer " + vectorProperties.token())
                .bodyValue(Map.of("prefix", documentId + ":"))
                .retrieve()
                .toBodilessEntity()
                .block()).run();

        log.info("Deleted vectors with prefix {}: from Upstash namespace {}", documentId, userId);
    }

    private RetrievalResult retrieve(UUID userId, String query, UUID documentId) {
        UpstashQueryResponse denseResponse = queryUpstash(userId, query, documentId, "DENSE");
        if (denseResponse == null || denseResponse.result() == null) {
            return new RetrievalResult(List.of(), null);
        }

        List<UpstashQueryResponse.Match> denseMatches = denseResponse.result();
        Double topScore = denseMatches.stream()
                .map(UpstashQueryResponse.Match::score)
                .max(Double::compareTo)
                .orElse(null);
        List<RetrievedChunk> denseChunks = denseMatches.stream()
                .filter(match -> match.data() != null)
                .map(match -> toRetrievedChunk(match, documentId, match.score()))
                .sorted((left, right) -> Double.compare(right.similarity(), left.similarity()))
                .toList();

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

        UpstashQueryResponse hybridResponse = queryUpstash(userId, query, documentId, "HYBRID");
        if (hybridResponse == null || hybridResponse.result() == null) {
            return new RetrievalResult(List.of(), topScore);
        }

        List<RetrievedChunk> hybridChunks = new ArrayList<>();
        for (UpstashQueryResponse.Match match : hybridResponse.result()) {
            Double denseScore = denseScores.get(match.id());
            if (denseScore != null && match.data() != null) {
                hybridChunks.add(toRetrievedChunk(match, documentId, denseScore));
            }
        }
        return new RetrievalResult(hybridChunks, topScore);
    }

    private UpstashQueryResponse queryUpstash(UUID userId, String query, UUID documentId, String queryMode) {
        validateConfig();
        String namespace = userId.toString();
        String auth = "Bearer " + vectorProperties.token();
        String filter = documentId != null ? "documentId = '" + documentId + "'" : null;
        UpstashQueryRequest request = new UpstashQueryRequest(
                query, ragProperties.topK(), true, true, filter, queryMode);

        Retry retry = retryRegistry.retry("vector");
        return Retry.decorateSupplier(retry,
                () -> vectorClient.queryData(namespace, auth, request)).get();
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
}
