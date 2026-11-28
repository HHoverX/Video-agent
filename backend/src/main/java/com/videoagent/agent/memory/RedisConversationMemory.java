package com.videoagent.agent.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.videoagent.agent.config.ConversationMemoryProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class RedisConversationMemory implements ConversationMemory {

    private static final Logger log = LoggerFactory.getLogger(RedisConversationMemory.class);

    private final ConversationRedisStore redisStore;
    private final ConversationMemoryProperties properties;

    public RedisConversationMemory(
        ConversationRedisStore redisStore,
        ConversationMemoryProperties properties
    ) {
        this.redisStore = redisStore;
        this.properties = properties;
    }

    @Override
    public ConversationHistory load(long userId, long videoId, String requestId) {
        try {
            return redisStore.load(userId, videoId).boundedTo(properties.maxContextChars());
        } catch (RuntimeException | JsonProcessingException exception) {
            log.warn("event=memory.load.failure requestId={} userId={} videoId={} exceptionClass={}",
                requestId, userId, videoId, exception.getClass().getSimpleName());
            return ConversationHistory.empty();
        }
    }

    @Override
    public void appendTurn(
        long userId,
        long videoId,
        ConversationTurn turn,
        String requestId
    ) {
        try {
            redisStore.append(userId, videoId, turn);
        } catch (RuntimeException | JsonProcessingException exception) {
            log.warn("event=memory.append.failure requestId={} userId={} videoId={} exceptionClass={}",
                requestId, userId, videoId, exception.getClass().getSimpleName());
        }
    }
}
