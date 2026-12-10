package com.videoagent.asr;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

@ConfigurationProperties(prefix = "videoagent.ai.asr")
public record AsrProviderProperties(
    String provider,
    String apiKey,
    String model,
    String baseUrl,
    Duration timeout,
    List<String> languageHints,
    Integer maxConcurrency,
    Integer globalMaxConcurrency,
    Integer chunkMaxRetries
) {

    public static final int DEFAULT_MAX_CONCURRENCY = 4;
    public static final int DEFAULT_GLOBAL_MAX_CONCURRENCY = 8;
    public static final int DEFAULT_CHUNK_MAX_RETRIES = 1;
    private static final int MAX_ALLOWED_CONCURRENCY = 16;
    private static final int MAX_ALLOWED_GLOBAL_CONCURRENCY = 32;
    private static final int MAX_ALLOWED_CHUNK_RETRIES = 3;

    private static final String DEFAULT_GROQ_MODEL = "whisper-large-v3-turbo";
    private static final String DEFAULT_GROQ_BASE_URL = "https://api.groq.com/openai/v1";
    private static final String DEFAULT_DASHSCOPE_MODEL = "fun-asr-flash-2026-06-15";
    private static final String DEFAULT_DASHSCOPE_BASE_URL =
        "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation";
    private static final String DASHSCOPE_GENERATION_PATH =
        "/api/v1/services/aigc/multimodal-generation/generation";

    public AsrProviderProperties(
        String provider,
        String apiKey,
        String model,
        String baseUrl,
        Duration timeout,
        List<String> languageHints
    ) {
        this(
            provider,
            apiKey,
            model,
            baseUrl,
            timeout,
            languageHints,
            DEFAULT_MAX_CONCURRENCY,
            DEFAULT_GLOBAL_MAX_CONCURRENCY,
            DEFAULT_CHUNK_MAX_RETRIES
        );
    }

    @ConstructorBinding
    public AsrProviderProperties {
        provider = defaultIfBlank(provider, "mock").toLowerCase(java.util.Locale.ROOT);
        apiKey = apiKey == null ? "" : apiKey.strip();
        model = defaultIfBlank(model, defaultModel(provider));
        baseUrl = defaultIfBlank(baseUrl, defaultBaseUrl(provider));
        timeout = timeout == null ? Duration.ofSeconds(60) : timeout;
        languageHints = languageHints == null ? List.of() : List.copyOf(languageHints.stream()
            .filter(Objects::nonNull)
            .map(String::strip)
            .filter(hint -> !hint.isBlank())
            .toList());
        maxConcurrency = maxConcurrency == null ? DEFAULT_MAX_CONCURRENCY : maxConcurrency;
        globalMaxConcurrency = globalMaxConcurrency == null
            ? Math.max(DEFAULT_GLOBAL_MAX_CONCURRENCY, maxConcurrency)
            : globalMaxConcurrency;
        chunkMaxRetries = chunkMaxRetries == null ? DEFAULT_CHUNK_MAX_RETRIES : chunkMaxRetries;
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("ASR timeout must be positive");
        }
        if (maxConcurrency < 1 || maxConcurrency > MAX_ALLOWED_CONCURRENCY) {
            throw new IllegalArgumentException("ASR maxConcurrency must be between 1 and " + MAX_ALLOWED_CONCURRENCY);
        }
        if (globalMaxConcurrency < maxConcurrency || globalMaxConcurrency > MAX_ALLOWED_GLOBAL_CONCURRENCY) {
            throw new IllegalArgumentException(
                "ASR globalMaxConcurrency must be between maxConcurrency and " + MAX_ALLOWED_GLOBAL_CONCURRENCY
            );
        }
        if (chunkMaxRetries < 0 || chunkMaxRetries > MAX_ALLOWED_CHUNK_RETRIES) {
            throw new IllegalArgumentException("ASR chunkMaxRetries must be between 0 and " + MAX_ALLOWED_CHUNK_RETRIES);
        }
    }

    public boolean hasGroqConfiguration() {
        return !apiKey.isBlank() && !model.isBlank() && !baseUrl.isBlank();
    }

    public boolean hasDashScopeConfiguration() {
        return !apiKey.isBlank() && !model.isBlank() && !baseUrl.isBlank();
    }

    public String transcriptionUrl() {
        String normalized = baseUrl.endsWith("/")
            ? baseUrl.substring(0, baseUrl.length() - 1)
            : baseUrl;
        if (normalized.endsWith("/audio/transcriptions")) {
            return normalized;
        }
        return normalized + "/audio/transcriptions";
    }

    public String generationUrl() {
        String normalized = stripTrailingSlash(baseUrl);
        if (normalized.endsWith(DASHSCOPE_GENERATION_PATH)) {
            return normalized;
        }
        return normalized + DASHSCOPE_GENERATION_PATH;
    }

    private static String defaultModel(String provider) {
        return provider.equals("dashscope") ? DEFAULT_DASHSCOPE_MODEL : DEFAULT_GROQ_MODEL;
    }

    private static String defaultBaseUrl(String provider) {
        return provider.equals("dashscope") ? DEFAULT_DASHSCOPE_BASE_URL : DEFAULT_GROQ_BASE_URL;
    }

    private static String stripTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }
}
