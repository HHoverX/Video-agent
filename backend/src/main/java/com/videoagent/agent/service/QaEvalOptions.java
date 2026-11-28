package com.videoagent.agent.service;

import com.videoagent.rag.retrieval.TranscriptRetriever.RetrievalMode;

import java.util.Objects;

public record QaEvalOptions(RetrievalMode retrievalMode, boolean disableRuleRouter) {
    public QaEvalOptions {
        Objects.requireNonNull(retrievalMode);
    }
}
