package com.videoagent.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoagent.agent.dto.AgenticCitation;
import com.videoagent.agent.dto.AgenticQaResponse;
import com.videoagent.agent.evidence.EvidenceItem;
import com.videoagent.agent.evidence.EvidenceSourceType;
import com.videoagent.agent.service.AgenticVideoQaService;
import com.videoagent.agent.service.QaEvalResult;
import com.videoagent.common.exception.ErrorCode;
import com.videoagent.common.exception.VideoAgentException;
import com.videoagent.eval.QaEvaluation.Metrics;
import com.videoagent.eval.QaEvaluation.Scenario;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QaEvaluationTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void comparesAllScenariosAndWritesReportFromSampleDataset(@TempDir Path directory) throws Exception {
        var sample = dataset("sample-eval-dataset.json");
        assertThat(dataset("eval-dataset-template.json")).hasSize(4);
        var qa = mock(AgenticVideoQaService.class);
        for (Scenario scenario : Scenario.values()) {
            boolean plannerOnly = scenario.options.disableRuleRouter();
            boolean bm25 = scenario == Scenario.BM25_ONLY_RULE_ROUTER;
            boolean dense = scenario == Scenario.DENSE_ONLY_RULE_ROUTER;
            List<QaEvalResult> responses = List.of(
                answer("LLM_PLANNER", bm25 ? "GET_VIDEO_SUMMARY" : "SEARCH_TRANSCRIPT",
                    "jieba | lowercase", EvidenceSourceType.TRANSCRIPT_SEARCH, dense ? 10L : 175_000L,
                    dense ? 20L : 175_000L, bm25, 2, 40),
                answer(plannerOnly ? "LLM_PLANNER" : "RULE_SUMMARY", "GET_VIDEO_SUMMARY",
                    "混合检索", EvidenceSourceType.SUMMARY, null, null, false, plannerOnly ? 2 : 1, 10),
                answer(plannerOnly ? "LLM_PLANNER" : "RULE_TIME", "GET_TRANSCRIPT_BY_TIME",
                    "向量检索", EvidenceSourceType.TRANSCRIPT_TIME, 55_000L, 60_000L, false,
                    plannerOnly ? 2 : 1, 20),
                new QaEvalResult(new AgenticQaResponse(dense ? "猜测" : AgenticVideoQaService.REFUSAL_ANSWER,
                    "FALLBACK_SEARCH", List.of("SEARCH_TRANSCRIPT"), List.of()), List.of(), 1, 30, 10, 0));
            for (int i = 0; i < sample.size(); i++) {
                when(qa.answerForEvaluation(7L, 1L, sample.get(i).question(), scenario.options))
                    .thenReturn(responses.get(i));
            }
        }
        AtomicInteger calls = new AtomicInteger();
        var judge = EvalJudge.create("true", mapper, () -> prompt -> {
            assertThat(prompt).contains("question", "referencePoints", "retrievedEvidence", "actualAnswer");
            if (calls.getAndIncrement() == 0) {
                throw new IllegalStateException("provider failure");
            }
            return """
                {"faithfulness":5,"relevance":4,"reason":"有证据支持"}
                """;
        });

        var results = QaEvaluation.run(qa, 7L, 1L, sample, Scenario.configured(null), 5_000, judge);
        assertThat(results).hasSize(4);
        assertThat(calls).hasValue(16);
        Metrics hybrid = Metrics.from(results.get(0).cases());
        assertThat(hybrid.retrievalHitRate()).isEqualTo(OptionalDouble.of(1));
        assertThat(hybrid.toolAccuracy()).isEqualTo(OptionalDouble.of(1));
        assertThat(hybrid.ruleFastPathRate()).isEqualTo(OptionalDouble.of(0.5));
        assertThat(hybrid.citationValidityRate()).isEqualTo(OptionalDouble.of(1));
        assertThat(hybrid.refusalAccuracy()).isEqualTo(OptionalDouble.of(1));
        assertThat(hybrid.avgLatencyMs()).isEqualTo(OptionalDouble.of(25));
        assertThat(hybrid.p95LatencyMs()).isEqualTo(OptionalDouble.of(40));
        assertThat(hybrid.avgLlmCalls()).isEqualTo(OptionalDouble.of(1.25));
        assertThat(hybrid.estimatedInputTokens()).isEqualTo(70);
        assertThat(hybrid.estimatedOutputTokens()).isEqualTo(15);
        assertThat(hybrid.avgFaithfulness()).isEqualTo(OptionalDouble.of(5));
        assertThat(hybrid.avgRelevance()).isEqualTo(OptionalDouble.of(4));
        Metrics dense = Metrics.from(results.get(1).cases());
        assertThat(dense.retrievalHitRate()).isEqualTo(OptionalDouble.of(0.5));
        assertThat(dense.refusalAccuracy()).isEqualTo(OptionalDouble.of(0.75));
        Metrics bm25 = Metrics.from(results.get(2).cases());
        assertThat(bm25.toolAccuracy()).isEqualTo(OptionalDouble.of(0.75));
        assertThat(bm25.citationValidityRate()).isEqualTo(OptionalDouble.of(0.75));
        Metrics plannerOnly = Metrics.from(results.get(3).cases());
        assertThat(plannerOnly.ruleFastPathRate()).isEqualTo(OptionalDouble.of(0));
        assertThat(plannerOnly.avgLlmCalls()).isEqualTo(OptionalDouble.of(1.75));
        assertThat(Scenario.configured("DENSE_ONLY_RULE_ROUTER, HYBRID_RRF_ALWAYS_PLANNER"))
            .containsExactly(Scenario.DENSE_ONLY_RULE_ROUTER, Scenario.HYBRID_RRF_ALWAYS_PLANNER);
        assertThatThrownBy(() -> Scenario.configured("unknown")).isInstanceOf(IllegalArgumentException.class);

        Path report = EvalReport.write(directory, results, 5_000);
        assertThat(report.getFileName().toString()).matches("eval-report-.*[.]md");
        assertThat(Files.readString(report)).contains("## 消融对比", "## 按题型拆分", "## Bad Case",
            "执行错误数", "HYBRID_RRF_ALWAYS_PLANNER", "DETAIL_SEARCH",
            "Judge error (IllegalStateException: provider failure)",
            "未命中时间段", "工具不匹配", "引用无效", "拒答不匹配", "jieba \\| lowercase", "有证据支持", "N/A");
    }

    @Test
    void isolatesSingleQuestionFailureWithoutAbortingEvaluationOrReport(@TempDir Path directory) throws Exception {
        var sample = dataset("sample-eval-dataset.json");
        var qa = mock(AgenticVideoQaService.class);
        when(qa.answerForEvaluation(7L, 1L, sample.get(0).question(), Scenario.HYBRID_RRF_RULE_ROUTER.options))
            .thenThrow(new VideoAgentException(ErrorCode.LLM_SUMMARY_FAILED, "rate limited"));
        when(qa.answerForEvaluation(7L, 1L, sample.get(1).question(), Scenario.HYBRID_RRF_RULE_ROUTER.options))
            .thenReturn(answer("RULE_SUMMARY", "GET_VIDEO_SUMMARY", "混合检索",
                EvidenceSourceType.SUMMARY, null, null, false, 1, 10));
        when(qa.answerForEvaluation(7L, 1L, sample.get(2).question(), Scenario.HYBRID_RRF_RULE_ROUTER.options))
            .thenReturn(answer("RULE_TIME", "GET_TRANSCRIPT_BY_TIME", "向量检索",
                EvidenceSourceType.TRANSCRIPT_TIME, 55_000L, 60_000L, false, 1, 20));
        when(qa.answerForEvaluation(7L, 1L, sample.get(3).question(), Scenario.HYBRID_RRF_RULE_ROUTER.options))
            .thenReturn(new QaEvalResult(new AgenticQaResponse(AgenticVideoQaService.REFUSAL_ANSWER,
                "FALLBACK_SEARCH", List.of("SEARCH_TRANSCRIPT"), List.of()), List.of(), 1, 30, 10, 0));

        AtomicInteger judgeCalls = new AtomicInteger();
        var judge = EvalJudge.create("true", mapper, () -> prompt -> {
            judgeCalls.incrementAndGet();
            return "{\"faithfulness\":5,\"relevance\":5,\"reason\":\"完整准确\"}";
        });

        var results = QaEvaluation.run(qa, 7L, 1L, sample, List.of(Scenario.HYBRID_RRF_RULE_ROUTER), 5_000, judge);
        assertThat(judgeCalls).hasValue(3);
        var cases = results.getFirst().cases();
        assertThat(cases).hasSize(4);
        assertThat(cases.getFirst().executionError()).isEqualTo("VideoAgentException: LLM_SUMMARY_FAILED");
        assertThat(cases.getFirst().passed()).isFalse();
        assertThat(cases.getFirst().retrievalHit()).isFalse();
        assertThat(cases.getFirst().refusalCorrect()).isFalse();

        Metrics metrics = Metrics.from(cases);
        assertThat(metrics.retrievalHitRate()).isEqualTo(OptionalDouble.of(0.5));
        assertThat(metrics.toolAccuracy()).isEqualTo(OptionalDouble.of(0.75));
        assertThat(metrics.citationValidityRate()).isEqualTo(OptionalDouble.of(0.75));
        assertThat(metrics.refusalAccuracy()).isEqualTo(OptionalDouble.of(0.75));
        assertThat(metrics.passRate()).isEqualTo(OptionalDouble.of(0.75));

        Path report = EvalReport.write(directory, results, 5_000);
        assertThat(Files.readString(report)).contains(
            "| HYBRID_RRF_RULE_ROUTER | 4 | 1 |",
            "执行失败 (VideoAgentException: LLM_SUMMARY_FAILED)"
        );
    }

    @Test
    void allowsOptionalEmptyListsInDatasetJsonAndResolvesBackendTargetReportDir() throws Exception {
        String json = """
            [
              {
                "id": "Q10",
                "category": "UNANSWERABLE",
                "question": "视频里提过火星吗？",
                "expectedTools": ["SEARCH_TRANSCRIPT"],
                "shouldRefuse": true
              }
            ]
            """;
        List<EvalQuestion> parsed = mapper.readValue(json, new TypeReference<>() {});
        assertThat(parsed).singleElement().satisfies(q -> {
            assertThat(q.expectedTimeRanges()).isEmpty();
            assertThat(q.referencePoints()).isEmpty();
        });
        assertThat(QaOfflineEvaluationRunnerTest.reportDirectory().normalize().toString().replace('\\', '/'))
            .endsWith("/backend/target/eval-reports");
    }

    @Test
    void judgeIsOffByDefaultTruncatesLongReasonSupportsCodeFenceAndRejectsInvalidResponses() throws Exception {
        var question = dataset("sample-eval-dataset.json").getFirst();
        var qa = answer("LLM_PLANNER", "SEARCH_TRANSCRIPT", "jieba",
            EvidenceSourceType.TRANSCRIPT_SEARCH, 0L, 100L, false, 2, 50);
        var disabled = EvalJudge.create(null, mapper, () -> {
            throw new AssertionError("Judge must not initialize");
        });
        assertThat(disabled.evaluate(question, qa)).isEqualTo(new EvalJudge.Result(null, null, null, null));

        var truncated = EvalJudge.create("true", mapper, () -> prompt ->
            "```json\n{\"faithfulness\":5,\"relevance\":4,\"reason\":\"" + "长".repeat(90) + "\"}\n```")
            .evaluate(question, qa);
        assertThat(truncated.error()).isNull();
        assertThat(truncated.faithfulness()).isEqualTo(5);
        assertThat(truncated.relevance()).isEqualTo(4);
        assertThat(truncated.reason()).hasSize(80);

        for (String invalid : List.of(
            "not json",
            "{\"faithfulness\":6,\"relevance\":4,\"reason\":\"越界\"}",
            "{\"faithfulness\":1,\"relevance\":\"4\",\"reason\":\"类型错误\"}",
            "{\"faithfulness\":1,\"relevance\":4,\"reason\":\"\"}",
            "{\"faithfulness\":1,\"relevance\":4,\"reason\":\"多余内容\"} {}"
        )) {
            var result = EvalJudge.create("true", mapper, () -> prompt -> invalid).evaluate(question, qa);
            assertThat(result.faithfulness()).isNull();
            assertThat(result.error()).contains(":");
        }
        var unconfigured = EvalJudge.create("true", mapper, () -> {
            throw new IllegalStateException("invalid settings");
        });
        assertThat(unconfigured.evaluate(question, qa).error())
            .contains("IllegalStateException", "invalid settings");
    }

    private List<EvalQuestion> dataset(String name) throws Exception {
        try (InputStream input = getClass().getResourceAsStream("/eval/" + name)) {
            return mapper.readValue(input, new TypeReference<>() {});
        }
    }

    private QaEvalResult answer(
        String strategy, String tool, String text, EvidenceSourceType source, Long start, Long end,
        boolean forged, int calls, long latency
    ) {
        var evidence = new EvidenceItem("E1", source, text, start, end, null, null, List.of(), null);
        var citation = new AgenticCitation(source.name(), forged ? Long.valueOf(0) : start, end, text);
        var response = new AgenticQaResponse(text, strategy, List.of(tool), List.of(citation));
        return new QaEvalResult(response, List.of(evidence), calls, latency, 20, 5);
    }
}
