package com.videoagent.eval;

import com.videoagent.agent.dto.AgenticCitation;
import com.videoagent.agent.dto.AgenticQaResponse;
import com.videoagent.agent.plan.RetrievalStrategy;
import com.videoagent.agent.service.AgenticVideoQaService;
import com.videoagent.agent.service.QaEvalOptions;
import com.videoagent.agent.service.QaEvalResult;
import com.videoagent.common.exception.VideoAgentException;
import com.videoagent.rag.retrieval.TranscriptRetriever.RetrievalMode;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.ToLongFunction;

final class QaEvaluation {
    enum Scenario {
        HYBRID_RRF_RULE_ROUTER(RetrievalMode.HYBRID_RRF, false),
        DENSE_ONLY_RULE_ROUTER(RetrievalMode.DENSE_ONLY, false),
        BM25_ONLY_RULE_ROUTER(RetrievalMode.BM25_ONLY, false),
        HYBRID_RRF_ALWAYS_PLANNER(RetrievalMode.HYBRID_RRF, true);

        final QaEvalOptions options;

        Scenario(RetrievalMode mode, boolean disableRuleRouter) {
            options = new QaEvalOptions(mode, disableRuleRouter);
        }

        static List<Scenario> configured(String value) {
            if (value == null || value.isBlank()) {
                return List.of(values());
            }
            return Arrays.stream(value.split(",", -1)).map(String::strip)
                .map(Scenario::valueOf).distinct().toList();
        }
    }

    static List<ScenarioResult> run(
        AgenticVideoQaService service, long videoId, long userId, List<EvalQuestion> questions,
        List<Scenario> scenarios, long toleranceMs, EvalJudge judge
    ) {
        if (toleranceMs < 0 || questions.isEmpty()
            || questions.stream().map(EvalQuestion::id).distinct().count() != questions.size()) {
            throw new IllegalArgumentException("Evaluation requires unique questions and non-negative tolerance");
        }
        return scenarios.stream().map(scenario -> {
            List<CaseResult> cases = questions.stream().map(question -> {
                long startedAtNanos = System.nanoTime();
                try {
                    QaEvalResult qa = service.answerForEvaluation(videoId, userId, question.question(), scenario.options);
                    return score(question, qa, toleranceMs, judge.evaluate(question, qa));
                } catch (RuntimeException failure) {
                    long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
                    return failedCase(question, durationMs, failure);
                }
            }).toList();
            return new ScenarioResult(scenario, cases);
        }).toList();
    }

    private static CaseResult score(EvalQuestion question, QaEvalResult qa, long tolerance, EvalJudge.Result judge) {
        Boolean hit = null;
        if (!question.shouldRefuse() && !question.expectedTimeRanges().isEmpty()) {
            hit = qa.retrievedEvidence().stream().anyMatch(evidence ->
                validRange(evidence.startMs(), evidence.endMs()) && question.expectedTimeRanges().stream()
                    .anyMatch(range -> evidence.startMs() - range.endMs() <= tolerance
                        && range.startMs() - evidence.endMs() <= tolerance));
        }
        var response = qa.response();
        Set<String> actualTools = new HashSet<>(response.toolsUsed());
        Set<String> expectedTools = new HashSet<>(question.expectedTools().stream().map(Enum::name).toList());
        boolean refused = AgenticVideoQaService.REFUSAL_ANSWER.equals(response.answer());
        boolean validCitations = (refused || !response.citations().isEmpty())
            && response.citations().stream().allMatch(citation -> validCitation(citation, qa));
        boolean fastPath = RetrievalStrategy.RULE_TIME.name().equals(response.strategy())
            || RetrievalStrategy.RULE_SUMMARY.name().equals(response.strategy());
        return new CaseResult(question, qa, hit, actualTools.equals(expectedTools), fastPath,
            validCitations, refused == question.shouldRefuse(), judge, null);
    }

    private static CaseResult failedCase(EvalQuestion question, long durationMs, RuntimeException failure) {
        Boolean hit = !question.shouldRefuse() && !question.expectedTimeRanges().isEmpty() ? Boolean.FALSE : null;
        var emptyResponse = new AgenticQaResponse("", "ERROR", List.of(), List.of());
        var qa = new QaEvalResult(emptyResponse, List.of(), 0, Math.max(0L, durationMs), 0L, 0L);
        return new CaseResult(question, qa, hit, false, false, false, false,
            new EvalJudge.Result(null, null, null, null), formatExecutionError(failure));
    }

    private static String formatExecutionError(RuntimeException failure) {
        if (failure instanceof VideoAgentException exception) {
            return exception.getClass().getSimpleName() + ": " + exception.errorCode().name();
        }
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        String cleaned = message.replaceAll("\\R+", " ").strip();
        if (cleaned.length() > 120) {
            cleaned = cleaned.substring(0, 120) + "...";
        }
        return failure.getClass().getSimpleName() + ": " + cleaned;
    }

    private static boolean validCitation(AgenticCitation citation, QaEvalResult qa) {
        if (citation == null || citation.sourceType() == null) {
            return false;
        }
        boolean validTimes = switch (citation.sourceType()) {
            case "SUMMARY" -> citation.startMs() == null && citation.endMs() == null;
            case "TRANSCRIPT_TIME", "TRANSCRIPT_SEARCH" -> validRange(citation.startMs(), citation.endMs());
            default -> false;
        };
        return validTimes && qa.retrievedEvidence().stream().anyMatch(evidence ->
            citation.sourceType().equals(evidence.sourceType().name())
                && Objects.equals(citation.startMs(), evidence.startMs())
                && Objects.equals(citation.endMs(), evidence.endMs())
                && Objects.equals(citation.text(), evidence.text()));
    }

    private static boolean validRange(Long start, Long end) {
        return start != null && end != null && start >= 0 && start <= end;
    }

    record ScenarioResult(Scenario scenario, List<CaseResult> cases) {}

    record CaseResult(
        EvalQuestion question, QaEvalResult qa, Boolean retrievalHit, boolean toolCorrect,
        boolean ruleFastPath, boolean citationsValid, boolean refusalCorrect, EvalJudge.Result judge,
        String executionError
    ) {
        boolean passed() {
            return executionError == null && !Boolean.FALSE.equals(retrievalHit)
                && toolCorrect && citationsValid && refusalCorrect;
        }
    }

    record Metrics(
        OptionalDouble retrievalHitRate, OptionalDouble toolAccuracy, OptionalDouble ruleFastPathRate,
        OptionalDouble citationValidityRate, OptionalDouble refusalAccuracy, OptionalDouble passRate,
        OptionalDouble avgLatencyMs, OptionalDouble p95LatencyMs, OptionalDouble avgLlmCalls,
        long estimatedInputTokens, long estimatedOutputTokens,
        OptionalDouble avgFaithfulness, OptionalDouble avgRelevance
    ) {
        static Metrics from(List<CaseResult> cases) {
            long[] latency = cases.stream().mapToLong(result -> result.qa().durationMs()).sorted().toArray();
            OptionalDouble p95 = latency.length == 0 ? OptionalDouble.empty()
                : OptionalDouble.of(latency[(int) Math.ceil(latency.length * 0.95) - 1]);
            return new Metrics(
                rate(cases, CaseResult::retrievalHit), rate(cases, CaseResult::toolCorrect),
                rate(cases, CaseResult::ruleFastPath), rate(cases, CaseResult::citationsValid),
                rate(cases, CaseResult::refusalCorrect), rate(cases, CaseResult::passed),
                Arrays.stream(latency).average(), p95, usage(cases, QaEvalResult::llmCalls).average(),
                usage(cases, QaEvalResult::estimatedInputTokens).sum(),
                usage(cases, QaEvalResult::estimatedOutputTokens).sum(),
                judgeAverage(cases, EvalJudge.Result::faithfulness), judgeAverage(cases, EvalJudge.Result::relevance));
        }

        private static OptionalDouble rate(List<CaseResult> cases, Function<CaseResult, Boolean> metric) {
            return cases.stream().map(metric).filter(Objects::nonNull)
                .mapToInt(value -> value ? 1 : 0).average();
        }

        private static java.util.stream.LongStream usage(List<CaseResult> cases, ToLongFunction<QaEvalResult> metric) {
            return cases.stream().map(CaseResult::qa).mapToLong(metric);
        }

        private static OptionalDouble judgeAverage(List<CaseResult> cases, Function<EvalJudge.Result, Integer> score) {
            return cases.stream().map(CaseResult::judge).map(score).filter(Objects::nonNull)
                .mapToInt(Integer::intValue).average();
        }
    }
}
