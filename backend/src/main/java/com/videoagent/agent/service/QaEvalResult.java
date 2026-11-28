package com.videoagent.agent.service;

import com.videoagent.agent.dto.AgenticQaResponse;
import com.videoagent.agent.evidence.EvidenceItem;

import java.util.List;

public record QaEvalResult(
    AgenticQaResponse response,
    List<EvidenceItem> retrievedEvidence,
    int llmCalls,
    long durationMs,
    long estimatedInputTokens,
    long estimatedOutputTokens
) {
    public QaEvalResult {
        retrievedEvidence = List.copyOf(retrievedEvidence);
    }
}
