package com.videoagent.rag.retrieval;

import com.videoagent.rag.config.RagProperties;
import com.videoagent.rag.embedding.EmbeddingProvider;
import com.videoagent.rag.vector.MilvusTranscriptStore;
import com.videoagent.rag.vector.VectorPoint;
import com.videoagent.telemetry.QaTelemetryContext;
import com.videoagent.telemetry.QaTelemetryRoute;

import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Supplier;

/**
 * Retrieves relevant transcript chunks for a question in RAG mode. The vector
 * search always filters on userId + videoId, and returns the top-K chunks
 * ordered by hybrid relevance.
 */
@Component
public class TranscriptRetriever {

    public enum RetrievalMode {
        HYBRID_RRF, DENSE_ONLY, BM25_ONLY
    }

    private static final Logger log = LoggerFactory.getLogger(TranscriptRetriever.class);

    private final EmbeddingProvider embeddingProvider;
    private final MilvusTranscriptStore transcriptStore;
    private final ReciprocalRankFusion fusion;
    private final RagProperties properties;

    public TranscriptRetriever(
        EmbeddingProvider embeddingProvider,
        MilvusTranscriptStore transcriptStore,
        ReciprocalRankFusion fusion,
        RagProperties properties
    ) {
        this.embeddingProvider = embeddingProvider;
        this.transcriptStore = transcriptStore;
        this.fusion = fusion;
        this.properties = properties;
    }

    public List<RetrievedChunk> retrieve(long userId, long videoId, String question) {
        return retrieve(userId, videoId, question, RetrievalMode.HYBRID_RRF, () -> embeddingProvider.embedQuery(question));
    }

    public List<RetrievedChunk> retrieve(
        long userId,
        long videoId,
        String question,
        QaTelemetryContext telemetryContext,
        QaTelemetryRoute telemetryRoute
    ) {
        return retrieve(userId, videoId, question, telemetryContext, telemetryRoute, RetrievalMode.HYBRID_RRF);
    }

    public List<RetrievedChunk> retrieve(
        long userId,
        long videoId,
        String question,
        QaTelemetryContext telemetryContext,
        QaTelemetryRoute telemetryRoute,
        RetrievalMode mode
    ) {
        return retrieve(userId, videoId, question, mode,
            () -> embeddingProvider.embedQuery(question, telemetryContext, telemetryRoute));
    }

    private List<RetrievedChunk> retrieve(
        long userId, long videoId, String query, RetrievalMode mode, Supplier<float[]> embed
    ) {
        List<VectorPoint> dense = mode == RetrievalMode.BM25_ONLY ? List.of() : transcriptStore.searchDense(
            userId,
            videoId,
            embed.get(),
            properties.denseTopK()
        ).stream()
            .filter(hit -> hit.score() >= properties.denseMinimumScore())
            .toList();
        List<LexicalChunk> lexical = mode == RetrievalMode.DENSE_ONLY ? List.of() : transcriptStore.searchLexical(
            userId, videoId, query, properties.lexicalTopK());
        if (mode == RetrievalMode.DENSE_ONLY) {
            List<RetrievedChunk> result = dense.stream().limit(properties.finalEvidenceLimit())
                .map(hit -> new RetrievedChunk(hit.chunkIndex(), hit.text(), hit.startMs(), hit.endMs(),
                    hit.sourceSegmentIndexes(), hit.score()))
                .toList();
            log.info("[userId={}][videoId={}][stage=DENSE_RETRIEVAL][denseCount={}][finalCount={}]",
                userId, videoId, dense.size(), result.size());
            return result;
        }
        if (mode == RetrievalMode.BM25_ONLY) {
            List<RetrievedChunk> result = lexical.stream().limit(properties.finalEvidenceLimit())
                .map(hit -> new RetrievedChunk(hit.chunkIndex(), hit.text(), hit.startMs(), hit.endMs(),
                    hit.sourceSegmentIndexes(), (float) hit.lexicalScore()))
                .toList();
            log.info("[userId={}][videoId={}][stage=BM25_RETRIEVAL][lexicalCount={}][finalCount={}]",
                userId, videoId, lexical.size(), result.size());
            return result;
        }
        List<HybridCandidate> fused = fusion.fuse(
            videoId, dense, lexical, properties.rrfK());
        List<RetrievedChunk> result = fused.stream()
            .limit(properties.finalEvidenceLimit())
            .map(candidate -> new RetrievedChunk(
                candidate.chunkIndex(), candidate.text(), candidate.startMs(), candidate.endMs(),
                candidate.sourceSegmentIndexes(),
                (float) candidate.rrfScore()
            ))
            .toList();
        log.info("[userId={}][videoId={}][stage=HYBRID_RETRIEVAL][denseCount={}][lexicalCount={}][fusedCount={}][finalCount={}]",
            userId, videoId, dense.size(), lexical.size(), fused.size(), result.size());
        return result;
    }
}
