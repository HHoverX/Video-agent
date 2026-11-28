package com.videoagent.agent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "videoagent.agent.memory")
public record ConversationMemoryProperties(Duration ttl, Integer maxTurns, Integer maxContextChars) {

    public ConversationMemoryProperties {
        ttl = ttl == null ? Duration.ofHours(24) : ttl;
        maxTurns = maxTurns == null ? 5 : maxTurns;
        maxContextChars = maxContextChars == null ? 4_000 : maxContextChars;
        if (ttl.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("AGENT_MEMORY_TTL must be at least one second");
        }
        if (maxTurns <= 0) {
            throw new IllegalArgumentException("AGENT_MEMORY_MAX_TURNS must be positive");
        }
        if (maxContextChars < 256 || maxContextChars > 12_000) {
            throw new IllegalArgumentException(
                "AGENT_MEMORY_MAX_CONTEXT_CHARS must be between 256 and 12000");
        }
    }
}
