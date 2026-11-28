package com.videoagent.eval;

import com.videoagent.agent.plan.RetrievalTool;

import java.util.List;
import java.util.Objects;

record EvalQuestion(
    String id,
    Category category,
    String question,
    List<RetrievalTool> expectedTools,
    List<TimeRange> expectedTimeRanges,
    List<String> referencePoints,
    Boolean shouldRefuse
) {
    EvalQuestion {
        if (id == null || id.isBlank() || question == null || question.isBlank()) {
            throw new IllegalArgumentException("Each evaluation item requires an id and question");
        }
        Objects.requireNonNull(category);
        Objects.requireNonNull(shouldRefuse);
        expectedTools = List.copyOf(expectedTools);
        expectedTimeRanges = expectedTimeRanges == null ? List.of() : List.copyOf(expectedTimeRanges);
        referencePoints = referencePoints == null ? List.of() : List.copyOf(referencePoints);
    }

    enum Category {
        SUMMARY, TIME_LOOKUP, DETAIL_SEARCH, UNANSWERABLE
    }

    record TimeRange(Long startMs, Long endMs) {
        TimeRange {
            if (startMs == null || endMs == null || startMs < 0 || startMs > endMs) {
                throw new IllegalArgumentException("Invalid expected time range");
            }
        }
    }
}
