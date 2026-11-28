package com.videoagent.agent.memory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Short-lived conversational context. It helps resolve references in the
 * current question, but it is never evidence for the current answer.
 */
public record ConversationHistory(List<ConversationTurn> recentTurns) {

    public ConversationHistory {
        recentTurns = recentTurns == null ? List.of() : List.copyOf(recentTurns);
    }

    public static ConversationHistory empty() {
        return new ConversationHistory(List.of());
    }

    public ConversationHistory boundedTo(int maxChars) {
        int usedChars = 0;
        List<ConversationTurn> newestFirst = new ArrayList<>();
        for (int index = recentTurns.size() - 1; index >= 0; index--) {
            ConversationTurn turn = recentTurns.get(index);
            int turnChars = length(turn.question()) + length(turn.answer());
            if (usedChars + turnChars > maxChars) {
                if (newestFirst.isEmpty() && maxChars > 0) {
                    newestFirst.add(truncate(turn, maxChars));
                }
                break;
            }
            newestFirst.add(turn);
            usedChars += turnChars;
        }
        Collections.reverse(newestFirst);
        return new ConversationHistory(newestFirst);
    }

    private static ConversationTurn truncate(ConversationTurn turn, int maxChars) {
        String question = turn.question() == null ? "" : turn.question();
        String answer = turn.answer() == null ? "" : turn.answer();
        int questionChars = Math.min(question.length(), maxChars);
        String boundedQuestion = question.substring(0, questionChars);
        int answerChars = Math.min(answer.length(), maxChars - questionChars);
        return new ConversationTurn(boundedQuestion, answer.substring(0, answerChars));
    }

    private static int length(String value) {
        return value == null ? 0 : value.length();
    }
}
