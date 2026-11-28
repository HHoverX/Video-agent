package com.videoagent.agent.planner;

import static org.assertj.core.api.Assertions.assertThat;

import com.videoagent.agent.config.AgentProperties;
import com.videoagent.agent.context.AgenticQaContext;
import com.videoagent.agent.memory.ConversationHistory;
import com.videoagent.agent.memory.ConversationTurn;
import com.videoagent.agent.plan.RetrievalAction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

class RuleBasedRetrievalRouterTest {

    private final RuleBasedRetrievalRouter router =
        new RuleBasedRetrievalRouter(new AgentProperties(null, 2, 5_000L, 5_000L, null, null, null));
    private final AgenticQaContext context = new AgenticQaContext(1, 7, 3L, true, true, null);
    private final ConversationHistory empty = ConversationHistory.empty();

    @ParameterizedTest
    @CsvSource({
        "00:00 有什么, 0",
        "03:20 在讲什么, 200000",
        "01:02:03 在讲什么, 3723000",
        "第 3 分 20 秒说了什么, 200000",
        "3分20秒说了什么, 200000",
        "3分钟20秒说了什么, 200000",
        "第 3 分说了什么, 180000",
        "第 3 分钟讲了什么, 180000",
        "3分钟处讲了什么, 180000",
        "3分钟左右讲了什么, 180000",
        "开头说了什么, 0",
        "片头讲了什么, 0",
        "结尾说了什么, 4000000",
        "片尾说了什么, 4000000",
        "最后讲了什么, 4000000",
        "视频最后讲了什么, 4000000",
        "最后一段讲了什么, 4000000"
    })
    void routesExplicitTimeWithWindowAtConfiguredLimit(String question, long timeMs) {
        assertThat(router.route(context, question, empty, 4_000_000L))
            .containsExactly(RetrievalAction.byTime(timeMs, 5_000L));
    }

    @Test
    void capsUniqueTimePointsInQuestionOrder() {
        assertThat(router.route(context, "02:00、02:00、01:00、03:00 分别讲了什么？", empty, null))
            .containsExactly(RetrievalAction.byTime(120_000, 5_000), RetrievalAction.byTime(60_000, 5_000));
    }

    @ParameterizedTest
    @ValueSource(strings = {"-02:00 说了什么", "01:60 说了什么", "01:60:00 说了什么",
        "第3分60秒说了什么", "-3分钟处讲了什么", "- 3分钟处讲了什么", "3.5分钟处讲了什么",
        "结尾讲了什么", "为什么只得了3分", "这个视频有3分钟吗", "解释 Redis 的用途",
        "比较视频的核心要点", "具体概括缓存的细节"})
    void leavesAmbiguousOrInvalidQuestionsForPlanner(String question) {
        assertThat(router.route(context, question, empty, null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"作者最后选择了什么数据库？", "最后一个案例讲了什么？", "这个 bug 最后怎么解决的？"})
    void doesNotHijackSemanticQuestionsContainingBareLastWord(String question) {
        assertThat(router.route(context, question, empty, 4_000_000L)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"这个视频主要讲了什么？", "帮我总结一下", "核心要点是什么？", "大纲是什么？"})
    void overviewRequiresAvailableSummary(String question) {
        assertThat(router.route(context, question, empty, null)).containsExactly(RetrievalAction.summary());
        var withoutSummary = new AgenticQaContext(1, 7, 3L, true, false, null);
        assertThat(router.route(withoutSummary, question, empty, null)).isEmpty();
    }

    @Test
    void followsReferencesWithPlannerOnlyWhenHistoryExists() {
        var history = new ConversationHistory(List.of(new ConversationTurn("Redis 的用途", "用作缓存")));
        String question = "01:00 它为什么这样说？";
        assertThat(router.route(context, question, history, null)).isEmpty();
        assertThat(router.route(context, "01:00 前面提到的内容怎么理解？", history, null)).isEmpty();
        assertThat(router.route(context, "01:00 这种方案有什么缺点？", history, null)).isEmpty();
        assertThat(router.route(context, question, empty, null))
            .containsExactly(RetrievalAction.byTime(60_000, 5_000));
        assertThat(router.route(context, "这个视频主要讲了什么？", history, null))
            .containsExactly(RetrievalAction.summary());
    }

    @Test
    void rejectsEndingWithoutUsableTimestamp() {
        assertThat(router.route(context, "结尾讲了什么", empty, -1L)).isEmpty();
        assertThat(router.route(context, "结尾讲了什么", empty, Long.MAX_VALUE)).isEmpty();
    }
}
