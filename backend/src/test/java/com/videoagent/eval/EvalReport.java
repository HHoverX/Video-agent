package com.videoagent.eval;

import com.videoagent.eval.QaEvaluation.CaseResult;
import com.videoagent.eval.QaEvaluation.Metrics;
import com.videoagent.eval.QaEvaluation.ScenarioResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalDouble;

final class EvalReport {
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter
        .ofPattern("uuuuMMdd-HHmmss-SSSSSSSSS", Locale.ROOT).withZone(ZoneOffset.UTC);

    static Path write(Path directory, List<ScenarioResult> results, long toleranceMs) throws IOException {
        Files.createDirectories(directory);
        Path report = directory.resolve("eval-report-" + TIMESTAMP.format(Instant.now()) + ".md");
        return Files.writeString(report, render(results, toleranceMs), java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.StandardOpenOption.WRITE);
    }

    static String render(List<ScenarioResult> results, long toleranceMs) {
        StringBuilder markdown = new StringBuilder("# QA 离线评测\n\n");
        markdown.append("时间段命中容差 ").append(toleranceMs).append(" ms。")
            .append("工具准确率使用集合完全匹配，P95 使用最近秩。\n\n")
            .append("## 消融对比\n\n")
            .append("| 场景 | 题数 | 执行错误数 | retrievalHitRate | toolAccuracy | ruleFastPathRate | citationValidityRate | refusalAccuracy | avgLatencyMs | p95LatencyMs | avgLlmCalls | 估算输入 Token | 估算输出 Token | Judge 忠实度 | Judge 相关性 | Judge 错误数 |\n")
            .append("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (ScenarioResult result : results) {
            Metrics m = Metrics.from(result.cases());
            long executionErrors = result.cases().stream().filter(c -> c.executionError() != null).count();
            long judgeErrors = result.cases().stream().filter(c -> c.judge().error() != null).count();
            row(markdown, result.scenario(), result.cases().size(), executionErrors, m.retrievalHitRate(),
                m.toolAccuracy(), m.ruleFastPathRate(), m.citationValidityRate(), m.refusalAccuracy(),
                m.avgLatencyMs(), m.p95LatencyMs(), m.avgLlmCalls(), m.estimatedInputTokens(),
                m.estimatedOutputTokens(), m.avgFaithfulness(), m.avgRelevance(), judgeErrors);
        }
        markdown.append("\n## 按题型拆分\n\n")
            .append("| 场景 | 题型 | 题数 | 通过率 | 检索命中率 | 工具准确率 | 引用合法率 | 拒答准确率 |\n")
            .append("|---|---|---|---|---|---|---|---|\n");
        for (ScenarioResult result : results) {
            for (EvalQuestion.Category category : EvalQuestion.Category.values()) {
                List<CaseResult> cases = result.cases().stream()
                    .filter(c -> c.question().category() == category).toList();
                Metrics m = Metrics.from(cases);
                row(markdown, result.scenario(), category, cases.size(), m.passRate(), m.retrievalHitRate(),
                    m.toolAccuracy(), m.citationValidityRate(), m.refusalAccuracy());
            }
        }
        markdown.append("\n## Bad Case\n\n")
            .append("| 场景 | 题号 | 问题 | 预期工具 / 时间段 / 拒答 / 参考要点 | 实际路由 / 工具 | 实际回答 | 失败原因 / Judge 评语 |\n")
            .append("|---|---|---|---|---|---|---|\n");
        for (ScenarioResult result : results) {
            for (CaseResult item : result.cases()) {
                List<String> failures = failures(item);
                if (failures.isEmpty()) {
                    continue;
                }
                EvalQuestion q = item.question();
                var answer = item.qa().response();
                row(markdown, result.scenario(), q.id(), q.question(),
                    q.expectedTools() + " / " + q.expectedTimeRanges() + " / " + q.shouldRefuse()
                        + " / " + q.referencePoints(),
                    answer.strategy() + " / " + answer.toolsUsed(), answer.answer(), String.join("；", failures));
            }
        }
        return markdown.toString();
    }

    private static List<String> failures(CaseResult item) {
        List<String> failures = new ArrayList<>();
        if (item.executionError() != null) {
            failures.add("执行失败 (" + item.executionError() + ")");
            return failures;
        }
        if (Boolean.FALSE.equals(item.retrievalHit())) failures.add("未命中时间段");
        if (!item.toolCorrect()) failures.add("工具不匹配");
        if (!item.citationsValid()) failures.add("引用无效");
        if (!item.refusalCorrect()) failures.add("拒答不匹配");
        var judge = item.judge();
        if (judge.error() != null) failures.add("Judge error (" + judge.error() + ")");
        if (judge.reason() != null
            && (!failures.isEmpty() || judge.faithfulness() <= 2 || judge.relevance() <= 2)) {
            failures.add("Judge %d/%d %s".formatted(judge.faithfulness(), judge.relevance(), judge.reason()));
        }
        return failures;
    }

    private static void row(StringBuilder markdown, Object... values) {
        markdown.append('|');
        for (Object value : values) {
            String cell = value instanceof OptionalDouble number
                ? number.isPresent() ? String.format(Locale.ROOT, "%.3f", number.getAsDouble()) : "N/A"
                : String.valueOf(value);
            markdown.append(' ').append(cell.replace("\\", "\\\\").replace("|", "\\|")
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replaceAll("\\R", " ")).append(" |");
        }
        markdown.append('\n');
    }
}
