package com.videoagent.agent.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoagent.agent.config.ConversationMemoryProperties;

import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
class ConversationRedisStore {

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final ConversationMemoryProperties properties;

    ConversationRedisStore(
        StringRedisTemplate redis, ObjectMapper objectMapper, ConversationMemoryProperties properties
    ) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    ConversationHistory load(long userId, long videoId) throws JsonProcessingException {
        List<String> entries = redis.opsForList().range(key(userId, videoId), 0, -1);
        if (entries == null || entries.isEmpty()) {
            return ConversationHistory.empty();
        }
        List<ConversationTurn> turns = new ArrayList<>(entries.size());
        for (String entry : entries) {
            turns.add(objectMapper.readValue(entry, ConversationTurn.class));
        }
        return new ConversationHistory(turns);
    }

    void append(long userId, long videoId, ConversationTurn turn) throws JsonProcessingException {
        String key = key(userId, videoId);
        String entry = objectMapper.writeValueAsString(turn);
        redis.execute(new SessionCallback<List<Object>>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> List<Object> execute(RedisOperations<K, V> operations) {
                RedisOperations<String, String> session = (RedisOperations<String, String>) operations;
                session.multi();
                try {
                    session.opsForList().rightPush(key, entry);
                    session.opsForList().trim(key, -properties.maxTurns(), -1);
                    session.expire(key, properties.ttl());
                } catch (RuntimeException exception) {
                    session.discard();
                    throw exception;
                }
                return session.exec();
            }
        });
    }

    static String key(long userId, long videoId) {
        return "videoagent:qa:memory:v3:" + userId + ":" + videoId;
    }
}
