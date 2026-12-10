package com.videoagent.summary.provider;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

@ConfigurationProperties(prefix = "videoagent.ai.llm")
public record SummaryProviderProperties(
    String provider,
    String apiKey,
    String model,
    String baseUrl,
    Duration timeout,
    Integer maxRetries,
    String structuredOutputMode,
    Integer maxUserPromptChars,
    Integer summaryMaxTokens,
    Boolean summaryDisableThinking
) {
    public static final int DEFAULT_SUMMARY_MAX_TOKENS = 4096;
    private static final int MIN_SUMMARY_MAX_TOKENS = 256;
    private static final int MAX_SUMMARY_MAX_TOKENS = 8192;

    public SummaryProviderProperties(
        String provider,
        String apiKey,
        String model,
        String baseUrl,
        Duration timeout,
        Integer maxRetries,
        String structuredOutputMode
    ) {
        this(provider, apiKey, model, baseUrl, timeout, maxRetries, structuredOutputMode, null, null, null);
    }

    public SummaryProviderProperties(
        String provider,
        String apiKey,
        String model,
        String baseUrl,
        Duration timeout,
        Integer maxRetries,
        String structuredOutputMode,
        Integer maxUserPromptChars
    ) {
        this(provider, apiKey, model, baseUrl, timeout, maxRetries, structuredOutputMode, maxUserPromptChars, null, null);
    }

    public SummaryProviderProperties(
        String provider,
        String apiKey,
        String model,
        String baseUrl,
        Duration timeout,
        Integer maxRetries,
        String structuredOutputMode,
        Integer maxUserPromptChars,
        Integer summaryMaxTokens
    ) {
        this(
            provider,
            apiKey,
            model,
            baseUrl,
            timeout,
            maxRetries,
            structuredOutputMode,
            maxUserPromptChars,
            summaryMaxTokens,
            null
        );
    }

    @ConstructorBinding
    public SummaryProviderProperties {
        provider = defaultIfBlank(provider, "mock").toLowerCase();
        apiKey = apiKey == null ? "" : apiKey.strip();
        model = model == null ? "" : model.strip();
        baseUrl = baseUrl == null ? "" : baseUrl.strip();
        timeout = timeout == null ? Duration.ofSeconds(60) : timeout;
        maxRetries = maxRetries == null ? 1 : maxRetries;
        structuredOutputMode = defaultIfBlank(structuredOutputMode, "json_schema")
            .toLowerCase(java.util.Locale.ROOT);
        maxUserPromptChars = maxUserPromptChars == null ? 50_000 : maxUserPromptChars;
        summaryMaxTokens = summaryMaxTokens == null ? DEFAULT_SUMMARY_MAX_TOKENS : summaryMaxTokens;
        summaryDisableThinking = Boolean.TRUE.equals(summaryDisableThinking);
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("LLM timeout must be positive");
        }
        if (maxRetries < 0 || maxRetries > 3) {
            throw new IllegalArgumentException("LLM maxRetries must be between 0 and 3");
        }
        if (maxUserPromptChars <= 0) {
            throw new IllegalArgumentException("LLM maxUserPromptChars must be positive");
        }
        if (summaryMaxTokens < MIN_SUMMARY_MAX_TOKENS || summaryMaxTokens > MAX_SUMMARY_MAX_TOKENS) {
            throw new IllegalArgumentException(
                "LLM summaryMaxTokens must be between " + MIN_SUMMARY_MAX_TOKENS + " and " + MAX_SUMMARY_MAX_TOKENS
            );
        }
        if (!structuredOutputMode.equals("json_schema")
            && !structuredOutputMode.equals("json_object")
            && !structuredOutputMode.equals("prompting")) {
            throw new IllegalArgumentException(
                "LLM structuredOutputMode must be json_schema, json_object or prompting"
            );
        }
    }

    public boolean hasRealProviderConfiguration() {
        return !apiKey.isBlank() && !model.isBlank();
    }

    private static String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }
}
