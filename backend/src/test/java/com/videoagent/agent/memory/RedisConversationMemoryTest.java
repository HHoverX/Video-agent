package com.videoagent.agent.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoagent.agent.config.ConversationMemoryProperties;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;

class RedisConversationMemoryTest {

    private static final String KEY = "videoagent:qa:memory:v3:1:7";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ListOperations<String, String> list = mock(ListOperations.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConversationMemoryProperties properties = new ConversationMemoryProperties(null, null, null);
    private final RedisConversationMemory memory =
        new RedisConversationMemory(new ConversationRedisStore(redis, mapper, properties), properties);

    @Test
    void writesJsonAndRefreshesBoundedWindowInOneTransaction() throws Exception {
        when(redis.opsForList()).thenReturn(list);
        doAnswer(invocation -> invocation.<SessionCallback<?>>getArgument(0).execute(redis))
            .when(redis).execute(any(SessionCallback.class));
        var turn = new ConversationTurn("问题", "答案");

        memory.appendTurn(1, 7, turn, "request");

        var order = inOrder(redis, list);
        order.verify(redis).multi();
        order.verify(list).rightPush(KEY, mapper.writeValueAsString(turn));
        order.verify(list).trim(KEY, -5, -1);
        order.verify(redis).expire(KEY, Duration.ofHours(24));
        order.verify(redis).exec();
    }

    @Test
    void readsChronologicalJsonTurnsAndKeepsLatestWithinCharacterBudget() throws Exception {
        var oldest = new ConversationTurn("older", "a".repeat(3_999));
        var newest = new ConversationTurn("newest", "answer");
        when(redis.opsForList()).thenReturn(list);
        when(list.range(KEY, 0, -1)).thenReturn(List.of(
            mapper.writeValueAsString(oldest), mapper.writeValueAsString(newest)));

        assertThat(memory.load(1, 7, "request").recentTurns()).containsExactly(newest);
    }

    @Test
    void unavailableRedisReturnsEmptyHistoryAndDoesNotBlockWritingResponse() {
        var failure = new RedisConnectionFailureException("unavailable");
        when(redis.opsForList()).thenThrow(failure);
        when(redis.execute(any(SessionCallback.class))).thenThrow(failure);

        assertThat(memory.load(1, 7, "request")).isEqualTo(ConversationHistory.empty());
        memory.appendTurn(1, 7, new ConversationTurn("question", "answer"), "request");
    }
}
