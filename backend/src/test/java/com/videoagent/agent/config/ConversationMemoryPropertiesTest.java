package com.videoagent.agent.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.time.Duration;

class ConversationMemoryPropertiesTest {

    @Test
    void usesExpectedDefaultsWhenNull() {
        var properties = new ConversationMemoryProperties(null, null, null);

        assertThat(properties.ttl()).isEqualTo(Duration.ofHours(24));
        assertThat(properties.maxTurns()).isEqualTo(5);
        assertThat(properties.maxContextChars()).isEqualTo(4_000);
    }

    @Test
    void rejectsOutOfRangeValues() {
        assertThatThrownBy(() -> new ConversationMemoryProperties(Duration.ofMillis(999), 5, 4_000))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("AGENT_MEMORY_TTL");
        assertThatThrownBy(() -> new ConversationMemoryProperties(Duration.ofHours(1), 0, 4_000))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("AGENT_MEMORY_MAX_TURNS");
        assertThatThrownBy(() -> new ConversationMemoryProperties(Duration.ofHours(1), 5, 255))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("AGENT_MEMORY_MAX_CONTEXT_CHARS");
        assertThatThrownBy(() -> new ConversationMemoryProperties(Duration.ofHours(1), 5, 12_001))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("AGENT_MEMORY_MAX_CONTEXT_CHARS");
    }
}
