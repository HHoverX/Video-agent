package com.videoagent.agent.memory;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

class ConversationHistoryTest {

    @Test
    void keepsNewestTurnsInChronologicalOrderWithinBudget() {
        var oldest = new ConversationTurn("first question", "first answer");
        var middle = new ConversationTurn("middle", "answer");
        var newest = new ConversationTurn("latest", "answer");

        assertThat(new ConversationHistory(List.of(oldest, middle, newest)).boundedTo(24).recentTurns())
            .containsExactly(middle, newest);
    }

    @Test
    void truncatesOversizeNewestTurn() {
        var newest = new ConversationTurn("question", "long answer");

        assertThat(new ConversationHistory(List.of(newest)).boundedTo(10).recentTurns())
            .containsExactly(new ConversationTurn("question", "lo"));
    }
}
