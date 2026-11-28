package com.videoagent.agent.planner;

import com.videoagent.agent.config.AgentProperties;
import com.videoagent.agent.context.AgenticQaContext;
import com.videoagent.agent.memory.ConversationHistory;
import com.videoagent.agent.plan.RetrievalAction;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

@Component
public class RuleBasedRetrievalRouter {

    private static final Pattern FOLLOW_UP = Pattern.compile(
        "它|刚才|上面|上述|前面|这种|进一步|为什么这样说|那个|这个(?!视频)|这段|那段|具体呢|然后呢");
    private static final Pattern TIME = Pattern.compile(
        "(?<![\\p{N}.:：+\\-−])(?<negative>[-−]\\s*)?(?:"
            + "(?:(?<hours>[0-9]{1,2})[:：])?(?<minutes>[0-9]{1,2})[:：]"
            + "(?<seconds>[0-9]{2})(?![\\p{N}:：])"
            + "|(?<minutePoint>[0-9]{1,9})\\s*分钟\\s*(?:处|左右)"
            + "|(?<ordinalPrefix>第\\s*)?(?<ordinal>[0-9]{1,9})\\s*分(?:钟)?"
            + "(?:\\s*(?<ordinalSeconds>[0-9]{1,2})\\s*秒)?(?!\\s*[0-9]))"
            + "|(?<start>开头|片头)"
            + "|(?:视频|片子)?(?:结尾|片尾)|(?:视频|片子)最后|最后(?:一段|部分|讲了什么|说了什么)");
    private static final Pattern SUMMARY = Pattern.compile(
        "(?:这个|这部|整[个部]|该)?视频(?:的|里)?(?:主要|整体)(?:都)?讲了什么"
            + "|(?:帮我|请)?(?:简单|简要)?(?:总结|概括|概述)(?:一下|下)?(?:整个视频|这[个部]视频|视频(?:内容)?)?"
            + "|(?:视频(?:的)?)?(?:核心要点|主要内容|大纲|概要)(?:是|都有|有)?(?:什么|哪些)?");
    private static final Pattern NON_GLOBAL = Pattern.compile(
        "时间|分钟|秒|开头|片头|结尾|最后|[0-9][:：]|对比|相比|比较|区别|异同|差异|细节|具体|为什么|怎么|如何|哪一段|章节");

    private final AgentProperties properties;

    public RuleBasedRetrievalRouter(AgentProperties properties) {
        this.properties = properties;
    }

    public List<RetrievalAction> route(
        AgenticQaContext context, String question, ConversationHistory history, Long latestEndMs
    ) {
        if (!history.recentTurns().isEmpty() && FOLLOW_UP.matcher(question).find()) {
            return List.of();
        }

        if (context.hasTranscript()) {
            Set<RetrievalAction> actions = new LinkedHashSet<>();
            long windowMs = properties.timeLookupWindowMs();
            var matches = TIME.matcher(question);
            while (actions.size() < properties.maxToolCalls() && matches.find()) {
                Long timeMs = timeMs(matches, latestEndMs);
                if (timeMs != null && timeMs >= 0 && timeMs <= Long.MAX_VALUE - windowMs
                    && windowMs <= properties.maxTimeWindowMs()) {
                    actions.add(RetrievalAction.byTime(timeMs, windowMs));
                }
            }
            if (!actions.isEmpty()) {
                return List.copyOf(actions);
            }
        }

        String intent = question.strip().replaceFirst("[。？！?!]+$", "");
        if (context.hasSummary() && !NON_GLOBAL.matcher(intent).find() && SUMMARY.matcher(intent).matches()) {
            return List.of(RetrievalAction.summary());
        }
        return List.of();
    }

    private Long timeMs(MatchResult match, Long latestEndMs) {
        if (match.group("negative") != null) {
            return null;
        }
        if (match.group("start") != null) {
            return 0L;
        }
        if (match.group("minutePoint") != null) {
            return number(match, "minutePoint") * 60_000;
        }
        if (match.group("ordinal") != null) {
            if (match.group("ordinalPrefix") == null && match.group("ordinalSeconds") == null) {
                return null;
            }
            long seconds = number(match, "ordinalSeconds");
            return seconds < 60 ? number(match, "ordinal") * 60_000 + seconds * 1_000 : null;
        }
        if (match.group("minutes") != null) {
            long minutes = number(match, "minutes");
            long seconds = number(match, "seconds");
            if (seconds >= 60 || (match.group("hours") != null && minutes >= 60)) {
                return null;
            }
            return (number(match, "hours") * 3_600 + minutes * 60 + seconds) * 1_000;
        }
        return latestEndMs;
    }

    private long number(MatchResult match, String group) {
        String value = match.group(group);
        return value == null ? 0 : Long.parseLong(value);
    }
}
