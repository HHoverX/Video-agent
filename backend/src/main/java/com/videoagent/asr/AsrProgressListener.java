package com.videoagent.asr;

@FunctionalInterface
public interface AsrProgressListener {

    AsrProgressListener NOOP = (completedChunks, totalChunks) -> {
    };

    void onChunkCompleted(int completedChunks, int totalChunks);
}
