package com.videoagent.asr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.videoagent.common.exception.ErrorCode;
import com.videoagent.common.exception.VideoAgentException;
import com.videoagent.telemetry.AiUsageMetrics;
import com.videoagent.telemetry.AnalysisTelemetryContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

class DashScopeAsrProviderTest {

    private static final String GENERATION_PATH =
        "/api/v1/services/aigc/multimodal-generation/generation";
    private static final String TEST_CREDENTIAL = "unit-test-placeholder";

    @TempDir
    private Path tempDirectory;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void shouldSendOfficialJsonContractAndMapOnlyFinalSentenceMilliseconds() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> sseHeader = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        startServer(exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            sseHeader.set(exchange.getRequestHeaders().getFirst("X-DashScope-SSE"));
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "text/event-stream", """
                id:1
                event:result
                :HTTP_STATUS/200
                data:{"output":{"sentence":{"sentence_id":1,"sentence_end":false,"begin_time":0,"text":"临时结果"}},"request_id":"local-1"}

                id:2
                event:result
                data:{"output":{"sentence":{"sentence_id":1,"sentence_end":true,"begin_time":120,"end_time":1250,"text":"第一句","words":[{"text":"第","begin_time":120,"end_time":600,"punctuation":"","fixed":true},{"text":"一句","begin_time":600,"end_time":1250,"punctuation":"","fixed":true}]}},"request_id":"local-1"}

                id:3
                event:result
                :HTTP_STATUS/200
                data:{"output":{"sentence":{"sentence_id":2,"sentence_end":true,"begin_time":1250,"end_time":2500,"text":"第二句","words":[{"text":"第","begin_time":1250,"end_time":1800,"punctuation":"","fixed":true},{"text":"二句","begin_time":1800,"end_time":2500,"punctuation":"","fixed":true}]}},"request_id":"local-1"}

                """);
        });
        Path audio = createWav("dashscope.wav", 3);

        TranscriptionResult result = provider(Duration.ofSeconds(3)).transcribe(new AudioSource(audio));

        assertThat(result.segments()).hasSize(2);
        assertThat(result.segments()).extracting(TranscriptSegment::startMs)
            .containsExactly(120L, 1_250L);
        assertThat(result.segments()).extracting(TranscriptSegment::endMs)
            .containsExactly(1_250L, 2_500L);
        assertThat(result.segments()).extracting(TranscriptSegment::text)
            .containsExactly("第一句", "第二句");
        JsonNode finalSentence = objectMapper.readTree("""
            {"words":[{"text":"第","begin_time":120,"end_time":600,"punctuation":"","fixed":true},{"text":"一句","begin_time":600,"end_time":1250,"punctuation":"","fixed":true}]}
            """);
        assertThat(DashScopeAsrProvider.wordCount(finalSentence)).isEqualTo(2);
        assertThat(DashScopeAsrProvider.wordCount(objectMapper.readTree("{}"))).isZero();
        assertThat(DashScopeAsrProvider.wordCount(objectMapper.readTree("{\"words\":{}}"))).isZero();
        assertThat(authorization.get()).isEqualTo("Bearer " + TEST_CREDENTIAL);
        assertThat(sseHeader.get()).isEqualTo("enable");
        assertThat(contentType.get()).startsWith("application/json");

        JsonNode request = objectMapper.readTree(requestBody.get());
        assertThat(request.path("model").asText()).isEqualTo("fun-asr-flash-2026-06-15");
        assertThat(request.path("parameters").path("format").asText()).isEqualTo("wav");
        assertThat(request.path("parameters").path("sample_rate").asText()).isEqualTo("16000");
        assertThat(request.path("parameters").has("language_hints")).isFalse();
        String dataUri = request.path("input").path("messages").get(0)
            .path("content").get(0).path("input_audio").path("data").asText();
        assertThat(dataUri).startsWith("data:audio/wav;base64,");
        byte[] decoded = Base64.getDecoder().decode(dataUri.substring(dataUri.indexOf(',') + 1));
        assertThat(decoded).isEqualTo(Files.readAllBytes(audio));
    }

    @Test
    void shouldProcessLongAudioSequentiallyAndRunEvidenceSegmentationOnceGlobally() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        List<String> payloads = new java.util.ArrayList<>();
        startServer(exchange -> {
            payloads.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int requestIndex = requestCount.getAndIncrement();
            String body = requestIndex == 0
                ? finalEvent(1, 0, 1_000, "ab", words("a", 0, 500, "b", 500, 1_000))
                : finalEvent(1, 0, 900, "cd", words("c", 0, 450, "d", 450, 900));
            respond(exchange, 200, "text/event-stream", body);
        });
        long planningTargetChars = 44_000L;
        Path audio = createWav("long-sequential.wav", 2);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        TranscriptionResult result = provider(Duration.ofSeconds(3), planningTargetChars, new AiUsageMetrics(meterRegistry))
            .transcribe(new AudioSource(audio, 49), new AnalysisTelemetryContext(101L, 7L, 2, 1));

        assertThat(requestCount.get()).isEqualTo(2);
        for (String payload : payloads) {
            JsonNode request = objectMapper.readTree(payload);
            String dataUri = request.path("input").path("messages").get(0)
                .path("content").get(0).path("input_audio").path("data").asText();
            assertThat(dataUri.length()).isLessThanOrEqualTo((int) planningTargetChars);
        }
        assertThat(result.segments()).containsExactly(new TranscriptSegment(0, 1_929, "abcd"));
        assertThat(meterRegistry.get("videoagent.ai.logical.calls")
            .tag("stage", "asr").tag("outcome", "success").counter().count()).isEqualTo(1.0d);
        assertThat(meterRegistry.get("videoagent.ai.provider.requests")
            .tag("stage", "asr").tag("outcome", "success").counter().count()).isEqualTo(2.0d);
        assertNoGeneratedChunkDirectory();
    }

    @Test
    void shouldNormalizeCumulativeSnapshotsInsideEachLongAudioRequest() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        startServer(exchange -> {
            int requestIndex = requestCount.getAndIncrement();
            String body = requestIndex == 0
                ? finalEvent(1, 0, 500, "a", words("a", 0, 500))
                    + finalEvent(2, 0, 1_000, "ab", words("a", 0, 500, "b", 500, 1_000))
                : finalEvent(1, 0, 900, "cd", words("c", 0, 450, "d", 450, 900));
            respond(exchange, 200, "text/event-stream", body);
        });

        TranscriptionResult result = provider(Duration.ofSeconds(3), 44_000L)
            .transcribe(new AudioSource(createWav("long-cumulative.wav", 2), 49));

        assertThat(requestCount.get()).isEqualTo(2);
        assertThat(result.segments()).containsExactly(new TranscriptSegment(0, 1_929, "abcd"));
    }

    @Test
    void shouldRejectChunkLocalTimestampBeyondPhysicalChunkDurationAndCleanGeneratedFiles() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        startServer(exchange -> {
            requestCount.incrementAndGet();
            respond(exchange, 200, "text/event-stream", finalEvent(
                1, 0, 3_000, "ab", words("a", 0, 1_500, "b", 1_500, 3_000)
            ));
        });

        assertThatThrownBy(() -> provider(Duration.ofSeconds(3), 44_000L)
            .transcribe(new AudioSource(createWav("long-invalid-local-time.wav", 2), 49)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_RESPONSE_INVALID)
            );
        assertThat(requestCount.get()).isEqualTo(1);
        assertNoGeneratedChunkDirectory();
    }

    @Test
    void shouldRejectLongAudioChunkWithoutTimedWordEvidence() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        startServer(exchange -> {
            requestCount.incrementAndGet();
            respond(exchange, 200, "text/event-stream", finalEventWithoutWords(1, 0, 900, "fallback"));
        });

        assertThatThrownBy(() -> provider(Duration.ofSeconds(3), 44_000L)
            .transcribe(new AudioSource(createWav("long-missing-words.wav", 2), 49)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_RESPONSE_INVALID)
            );
        assertThat(requestCount.get()).isEqualTo(1);
        assertNoGeneratedChunkDirectory();
    }

    @Test
    void shouldRejectGlobalTimestampRegressionRatherThanSortingAcrossChunks() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        startServer(exchange -> {
            int requestIndex = requestCount.getAndIncrement();
            String body = requestIndex == 0
                ? finalEvent(1, 0, 2_000, "ab", words("a", 0, 1_000, "b", 1_000, 2_000))
                : finalEvent(1, 0, 900, "cd", words("c", 0, 450, "d", 450, 900));
            respond(exchange, 200, "text/event-stream", body);
        });

        assertThatThrownBy(() -> provider(Duration.ofSeconds(3), 44_000L)
            .transcribe(new AudioSource(createWav("long-global-regression.wav", 2), 49)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_RESPONSE_INVALID)
            );
        assertThat(requestCount.get()).isEqualTo(2);
    }

    @Test
    void shouldStopAfterMiddleLongAudioRequestFailureAndCleanGeneratedFiles() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        startServer(exchange -> {
            int requestIndex = requestCount.getAndIncrement();
            if (requestIndex == 1) {
                respond(exchange, 500, "application/json", "{}");
                return;
            }
            respond(exchange, 200, "text/event-stream", finalEvent(
                1, 0, 900, "ab", words("a", 0, 450, "b", 450, 900)
            ));
        });

        assertThatThrownBy(() -> provider(Duration.ofSeconds(3), 44_000L)
            .transcribe(new AudioSource(createWav("long-middle-failure.wav", 3), 49)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_REQUEST_FAILED)
            );
        assertThat(requestCount.get()).isEqualTo(2);
        assertNoGeneratedChunkDirectory();
    }

    @Test
    void shouldOmitLanguageHintsForEmptyAndBlankConfiguredValues() throws Exception {
        assertThat(requestForHints(List.of()).path("parameters").has("language_hints")).isFalse();
        assertThat(requestForHints(Arrays.asList(null, " ", "\t")).path("parameters").has("language_hints"))
            .isFalse();
    }

    @Test
    void shouldSendExplicitLanguageHintsInConfiguredOrder() throws Exception {
        assertThat(requestForHints(List.of("zh")).path("parameters").path("language_hints"))
            .extracting(JsonNode::asText)
            .containsExactly("zh");
        assertThat(requestForHints(List.of("en")).path("parameters").path("language_hints"))
            .extracting(JsonNode::asText)
            .containsExactly("en");
        assertThat(requestForHints(List.of("zh", "en", "zh")).path("parameters").path("language_hints"))
            .extracting(JsonNode::asText)
            .containsExactly("zh", "en", "zh");
    }

    @Test
    void shouldRejectSseWithoutAnyFinalSentence() throws Exception {
        startServer(exchange -> respond(exchange, 200, "text/event-stream", """
            event:result
            data:{"output":{"sentence":{"sentence_end":false,"begin_time":0,"text":"未完成"}}}

            """));
        Path audio = createWav("no-final.wav", 1);

        assertThatThrownBy(() -> provider(Duration.ofSeconds(3)).transcribe(new AudioSource(audio)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_RESPONSE_INVALID)
            );
    }

    @Test
    void shouldRefineCoarseFinalSentenceWhenTimedWordsAreCompleteAndFixedIsMissing() throws Exception {
        startServer(exchange -> respond(exchange, 200, "text/event-stream", """
            event:result
            data:{"output":{"sentence":{"sentence_end":true,"begin_time":0,"end_time":16000,"text":"ab","words":[{"text":"a","begin_time":0,"end_time":8000,"punctuation":""},{"text":"b","begin_time":8000,"end_time":16000,"punctuation":""}]}}}

            """));
        Path audio = createWav("coarse.wav", 20);

        TranscriptionResult result = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(audio, 49));

        assertThat(result.segments()).extracting(TranscriptSegment::startMs).containsExactly(0L, 8_000L);
        assertThat(result.segments()).extracting(TranscriptSegment::endMs).containsExactly(8_000L, 16_000L);
    }

    @Test
    void shouldPreserveCoarseFinalSentenceWhenAWordIsExplicitlyNotFixed() throws Exception {
        startServer(exchange -> respond(exchange, 200, "text/event-stream", """
            event:result
            data:{"output":{"sentence":{"sentence_end":true,"begin_time":0,"end_time":16000,"text":"ab","words":[{"text":"a","begin_time":0,"end_time":8000,"punctuation":"","fixed":false},{"text":"b","begin_time":8000,"end_time":16000,"punctuation":"","fixed":true}]}}}

            """));
        Path audio = createWav("unfixed.wav", 20);

        TranscriptionResult result = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(audio, 49));

        assertThat(result.segments()).containsExactly(new TranscriptSegment(0, 16_000, "ab"));
    }

    @Test
    void shouldUsePunctuationOnlyTimedWordsForCoarseSentenceRefinement() throws Exception {
        startServer(exchange -> respond(exchange, 200, "text/event-stream", """
            event:result
            data:{"output":{"sentence":{"sentence_end":true,"begin_time":0,"end_time":18000,"text":"甲。乙。丙。","words":[{"text":"甲","begin_time":0,"end_time":5000,"punctuation":"","fixed":true},{"text":"","begin_time":5000,"end_time":6000,"punctuation":"。","fixed":true},{"text":"乙","begin_time":6000,"end_time":11000,"punctuation":"","fixed":true},{"text":"","begin_time":11000,"end_time":12000,"punctuation":"。","fixed":true},{"text":"丙","begin_time":12000,"end_time":18000,"punctuation":"。","fixed":true}]}}}

            """));
        Path audio = createWav("punctuation-only.wav", 20);

        TranscriptionResult result = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(audio, 49));

        assertThat(result.segments()).extracting(TranscriptSegment::text)
            .containsExactly("甲。乙。", "丙。");
    }

    @Test
    void shouldCollapseCumulativeSnapshotsBeforeRefiningTheCanonicalCandidate() throws Exception {
        startServer(exchange -> respond(exchange, 200, "text/event-stream",
            finalEvent(1, 0, 16_000, "ab", words("a", 0, 8_000, "b", 8_000, 16_000))
                + finalEvent(2, 0, 24_000, "abc", words(
                    "a", 0, 8_000, "b", 8_000, 16_000, "c", 16_000, 24_000
                ))
        ));

        TranscriptionResult result = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("cumulative-two.wav", 30), 49));

        assertThat(result.segments()).extracting(TranscriptSegment::startMs)
            .containsExactly(0L, 8_000L, 16_000L);
        assertThat(result.segments()).extracting(TranscriptSegment::endMs)
            .containsExactly(8_000L, 16_000L, 24_000L);
    }

    @Test
    void shouldNormalizeLongRawCumulativeSnapshotBeforeCreatingFinalTranscriptSegments() throws Exception {
        int prefixWordCount = 1_000;
        int finalWordCount = 2_501;
        startServer(exchange -> respond(exchange, 200, "text/event-stream",
            finalEvent(1, 0, 12_000, "w".repeat(prefixWordCount),
                cumulativeLongWords(prefixWordCount, prefixWordCount, 12_000, 12_000))
                + finalEvent(2, 0, 24_000, "w".repeat(finalWordCount),
                    cumulativeLongWords(finalWordCount, prefixWordCount, 12_000, 24_000))
        ));

        TranscriptionResult result = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("long-cumulative-candidate.wav", 30), 49));

        assertThat(result.segments()).hasSizeGreaterThan(1);
        assertThat(result.segments()).extracting(TranscriptSegment::startMs).contains(0L);
        assertThat(result.segments()).extracting(TranscriptSegment::endMs).contains(24_000L);
        assertThat(result.segments()).allSatisfy(segment ->
            assertThat(segment.text().length()).isLessThanOrEqualTo(2_000)
        );
        assertMonotonic(result.segments());
    }

    @Test
    void shouldCollapseTheRealSevenSnapshotCumulativeShapeAndRefineOnlyTheLastSnapshot() throws Exception {
        int[] counts = {69, 107, 168, 222, 284, 313, 339};
        long[] ends = {20_820, 32_630, 55_030, 74_680, 95_870, 105_210, 115_520};
        StringBuilder body = new StringBuilder();
        for (int index = 0; index < counts.length; index++) {
            body.append(finalEvent(
                index + 1,
                1_280,
                ends[index],
                "w".repeat(counts[index]),
                cumulativeWords(counts[index], counts, ends)
            ));
        }
        startServer(exchange -> respond(exchange, 200, "text/event-stream", body.toString()));

        TranscriptionResult result = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("cumulative-seven.wav", 116), 116));

        assertThat(result.segments()).hasSizeLessThan(20);
        assertThat(result.segments().size()).isNotEqualTo(47);
        assertThat(result.segments().getFirst().startMs()).isEqualTo(1_280L);
        assertThat(result.segments().getLast().endMs()).isEqualTo(115_520L);
        assertThat(result.segments()).allSatisfy(segment -> assertThat(segment.text()).isEqualTo("w".repeat(segment.text().length())));
        assertMonotonic(result.segments());
    }

    @Test
    void shouldIgnoreExactDuplicateAndPreserveCumulativeChainFollowedByDistinctSentence() throws Exception {
        String first = finalEvent(1, 0, 8_000, "a", words("a", 0, 8_000));
        String cumulative = finalEvent(2, 0, 16_000, "ab", words("a", 0, 8_000, "b", 8_000, 16_000));
        String distinct = finalEvent(3, 16_500, 24_500, "c", words("c", 16_500, 24_500));
        startServer(exchange -> respond(exchange, 200, "text/event-stream", first + first + cumulative + distinct));

        TranscriptionResult result = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("duplicate-and-distinct.wav", 30), 49));

        assertThat(result.segments()).containsExactly(
            new TranscriptSegment(0, 8_000, "a"),
            new TranscriptSegment(8_000, 16_000, "b"),
            new TranscriptSegment(16_500, 24_500, "c")
        );
        assertMonotonic(result.segments());
    }

    @Test
    void shouldPreserveNonOverlappingFallbackSentencesAndRejectAmbiguousOverlaps() throws Exception {
        startServer(exchange -> respond(exchange, 200, "text/event-stream",
            finalEventWithoutWords(1, 0, 4_000, "fallback one")
                + finalEventWithoutWords(2, 4_500, 8_000, "fallback two")
        ));
        TranscriptionResult fallbackResult = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("fallback-distinct.wav", 10), 49));
        assertThat(fallbackResult.segments()).hasSize(2);

        stopServer();
        startServer(exchange -> respond(exchange, 200, "text/event-stream",
            finalEvent(1, 0, 8_000, "a", words("a", 0, 8_000))
                + finalEvent(2, 4_000, 12_000, "b", words("b", 4_000, 12_000))
        ));
        assertThatThrownBy(() -> provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("partial-overlap.wav", 15), 49)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_RESPONSE_INVALID)
            );

        stopServer();
        startServer(exchange -> respond(exchange, 200, "text/event-stream",
            finalEventWithoutWords(1, 0, 8_000, "fallback one")
                + finalEventWithoutWords(2, 0, 12_000, "fallback one extended")
        ));
        assertThatThrownBy(() -> provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("fallback-overlap.wav", 15), 49)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_RESPONSE_INVALID)
            );

        stopServer();
        startServer(exchange -> respond(exchange, 200, "text/event-stream",
            finalEvent(1, 0, 8_000, "a", words("a", 0, 8_000))
                + finalEvent(2, 0, 16_000, "xb", words(
                    "x", 0, 8_000, "b", 8_000, 16_000
                ))
        ));
        assertThatThrownBy(() -> provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("incompatible-prefix.wav", 20), 49)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_RESPONSE_INVALID)
            );
    }

    @Test
    void shouldUseTimedWordPrefixDespiteSentenceSpacingOrPunctuationFormattingDifferences() throws Exception {
        startServer(exchange -> respond(exchange, 200, "text/event-stream",
            finalEvent(1, 0, 8_000, "Hello,world", words("Hello", 0, 4_000, " world", 4_000, 8_000))
                + finalEvent(2, 0, 16_000, "Hello, world!again", words(
                    "Hello", 0, 4_000, " world", 4_000, 8_000, "again", 8_000, 16_000
                ))
        ));

        TranscriptionResult result = provider(Duration.ofSeconds(3))
            .transcribe(new AudioSource(createWav("formatting-variation.wav", 20), 49));

        assertThat(result.segments()).containsExactly(new TranscriptSegment(0, 16_000, "Hello, world!again"));
    }

    @Test
    void shouldRejectMalformedFinalSentenceEvent() throws Exception {
        startServer(exchange -> respond(exchange, 200, "text/event-stream", """
            event:result
            data:{not-json

            """));
        Path audio = createWav("malformed.wav", 1);

        assertThatThrownBy(() -> provider(Duration.ofSeconds(3)).transcribe(new AudioSource(audio)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception ->
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_RESPONSE_INVALID)
            );
    }

    @Test
    void shouldMapHttpFailureWithoutLeakingCredentialAudioOrResponseBody() throws Exception {
        startServer(exchange -> respond(
            exchange,
            403,
            "application/json",
            "{\"message\":\"provider-confidential-diagnostic\"}"
        ));
        Path audio = createWav("http-failure.wav", 1);

        assertThatThrownBy(() -> provider(Duration.ofSeconds(3)).transcribe(new AudioSource(audio)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception -> {
                // 403 is a deterministic provider rejection, not retryable.
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_PROVIDER_REJECTED);
                assertThat(exception.getMessage())
                    .contains("HTTP 403")
                    .doesNotContain(
                        TEST_CREDENTIAL,
                        "data:audio/wav;base64",
                        "provider-confidential-diagnostic"
                    );
            });
    }

    @Test
    void shouldMapTimeoutWithoutLeakingCredentialOrAudio() throws Exception {
        Path audio = createWav("timeout.wav", 1);
        AsrProviderProperties properties = properties(Duration.ofMillis(50), "http://127.0.0.1");
        RestClient timeoutClient = RestClient.builder()
            .requestFactory((uri, method) -> {
                throw new SocketTimeoutException("timed out");
            })
            .build();
        DashScopeAsrProvider provider = new DashScopeAsrProvider(
            properties,
            new AsrResultValidator(),
            timeoutClient,
            objectMapper
        );

        assertThatThrownBy(() -> provider.transcribe(new AudioSource(audio)))
            .isInstanceOfSatisfying(VideoAgentException.class, exception -> {
                assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_TIMEOUT);
                assertThat(exception.getMessage())
                    .doesNotContain(TEST_CREDENTIAL, "data:audio/wav;base64");
            });
    }

    private DashScopeAsrProvider provider(Duration timeout) {
        return provider(timeout, List.of());
    }

    private DashScopeAsrProvider provider(Duration timeout, List<String> languageHints) {
        return new DashScopeAsrProvider(
            properties(timeout, "http://127.0.0.1:" + server.getAddress().getPort(), languageHints),
            new AsrResultValidator()
        );
    }

    private DashScopeAsrProvider provider(Duration timeout, long planningTargetChars) {
        return provider(timeout, planningTargetChars, AiUsageMetrics.noop());
    }

    private DashScopeAsrProvider provider(
        Duration timeout,
        long planningTargetChars,
        AiUsageMetrics usageMetrics
    ) {
        return new DashScopeAsrProvider(
            serialProperties(timeout, "http://127.0.0.1:" + server.getAddress().getPort()),
            new AsrResultValidator(),
            RestClient.builder().build(),
            objectMapper,
            new com.videoagent.media.PcmWavAudioChunker(),
            planningTargetChars,
            usageMetrics
        );
    }

    private DashScopeAsrProvider provider(
        AsrProviderProperties properties,
        long planningTargetChars
    ) {
        return provider(properties, planningTargetChars, AiUsageMetrics.noop());
    }

    private DashScopeAsrProvider provider(
        AsrProviderProperties properties,
        long planningTargetChars,
        AiUsageMetrics usageMetrics
    ) {
        return new DashScopeAsrProvider(
            properties,
            new AsrResultValidator(),
            DashScopeAsrProvider.restClient(properties),
            objectMapper,
            new com.videoagent.media.PcmWavAudioChunker(),
            planningTargetChars,
            usageMetrics
        );
    }

    private AsrProviderProperties serialProperties(Duration timeout, String baseUrl) {
        return new AsrProviderProperties(
            "dashscope",
            TEST_CREDENTIAL,
            "fun-asr-flash-2026-06-15",
            baseUrl,
            timeout,
            List.of(),
            1,
            1,
            0
        );
    }

    private AsrProviderProperties concurrentProperties(
        Duration timeout,
        int maxConcurrency,
        int globalMaxConcurrency,
        int chunkMaxRetries
    ) {
        return new AsrProviderProperties(
            "dashscope",
            TEST_CREDENTIAL,
            "fun-asr-flash-2026-06-15",
            "http://127.0.0.1:" + server.getAddress().getPort(),
            timeout,
            List.of(),
            maxConcurrency,
            globalMaxConcurrency,
            chunkMaxRetries
        );
    }

    @Test
    void shouldTranscribeChunksConcurrentlyWithinBoundsAndMergeInChunkOrderEvenWhenOutOfOrder() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        CountDownLatch twoConcurrent = new CountDownLatch(2);
        startConcurrentServer(8, exchange -> {
            int active = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(active, Math::max);
            twoConcurrent.countDown();
            try {
                int marker = readMarkerByte(exchange);
                twoConcurrent.await(200, TimeUnit.MILLISECONDS);
                if (marker == 1) {
                    Thread.sleep(100);
                } else if (marker == 2) {
                    Thread.sleep(10);
                }
                String label = "c" + marker;
                respond(exchange, 200, "text/event-stream",
                    finalEvent(1, 0, 800, label, words(label, 0, 800)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                respond(exchange, 500, "application/json", "{}");
            } finally {
                inFlight.decrementAndGet();
            }
        });
        Path audio = createTaggedWav("concurrent-order.wav", 4);
        DashScopeAsrProvider concurrent = provider(concurrentProperties(Duration.ofSeconds(5), 2, 4, 0), 44_000L);

        TranscriptionResult result = concurrent.transcribe(
            new AudioSource(audio, 49),
            new AnalysisTelemetryContext(201L, 8L, 1, 0)
        );

        assertThat(maxInFlight.get()).isEqualTo(2);
        String combinedText = result.segments().stream().map(TranscriptSegment::text)
            .reduce("", String::concat);
        assertThat(combinedText).isEqualTo("c1c2c3c4");
        assertMonotonic(result.segments());
        assertNoGeneratedChunkDirectory();
    }

    @Test
    void shouldEnforceGlobalConcurrencyCapAcrossConcurrentTasks() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        CountDownLatch reachedCap = new CountDownLatch(3);
        startConcurrentServer(12, exchange -> {
            int active = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(active, Math::max);
            reachedCap.countDown();
            try {
                reachedCap.await(250, TimeUnit.MILLISECONDS);
                Thread.sleep(60);
                int marker = readMarkerByte(exchange);
                String label = "g" + marker;
                respond(exchange, 200, "text/event-stream",
                    finalEvent(1, 0, 800, label, words(label, 0, 800)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                respond(exchange, 500, "application/json", "{}");
            } finally {
                inFlight.decrementAndGet();
            }
        });
        Path audioA = createTaggedWav("global-cap-a.wav", 3);
        Path audioB = createTaggedWav("global-cap-b.wav", 3);
        DashScopeAsrProvider sharedProvider = provider(concurrentProperties(Duration.ofSeconds(5), 2, 3, 0), 44_000L);

        try (ExecutorService callers = Executors.newFixedThreadPool(2)) {
            Future<TranscriptionResult> first = callers.submit(() ->
                sharedProvider.transcribe(new AudioSource(audioA, 49), new AnalysisTelemetryContext(301L, 9L, 1, 0)));
            Future<TranscriptionResult> second = callers.submit(() ->
                sharedProvider.transcribe(new AudioSource(audioB, 49), new AnalysisTelemetryContext(302L, 10L, 1, 0)));
            assertThat(first.get(5, TimeUnit.SECONDS).segments()).isNotEmpty();
            assertThat(second.get(5, TimeUnit.SECONDS).segments()).isNotEmpty();
        }

        assertThat(maxInFlight.get()).isEqualTo(3);
    }

    @Test
    void shouldRetryTransientChunkFailureOnceAndNotRetryNonRetryableRejection() throws Exception {
        AtomicInteger totalRequests = new AtomicInteger();
        AtomicInteger chunk2Attempts = new AtomicInteger();
        startConcurrentServer(8, exchange -> {
            totalRequests.incrementAndGet();
            int marker = readMarkerByte(exchange);
            if (marker == 2 && chunk2Attempts.getAndIncrement() == 0) {
                exchange.getResponseHeaders().set("Retry-After", "0");
                respond(exchange, 429, "application/json", "{\"message\":\"rate limited\"}");
                return;
            }
            String label = "r" + marker;
            respond(exchange, 200, "text/event-stream",
                finalEvent(1, 0, 800, label, words(label, 0, 800)));
        });
        Path audio = createTaggedWav("retry-transient.wav", 3);
        DashScopeAsrProvider retryingProvider = provider(
            concurrentProperties(Duration.ofSeconds(5), 2, 4, 1), 44_000L
        );

        TranscriptionResult result = retryingProvider.transcribe(
            new AudioSource(audio, 49),
            new AnalysisTelemetryContext(401L, 11L, 1, 0)
        );

        assertThat(chunk2Attempts.get()).isEqualTo(2);
        assertThat(totalRequests.get()).isEqualTo(4);
        assertThat(result.segments().stream().map(TranscriptSegment::text).reduce("", String::concat))
            .isEqualTo("r1r2r3");

        stopServer();
        AtomicInteger rejectedAttempts = new AtomicInteger();
        startConcurrentServer(4, exchange -> {
            int marker = readMarkerByte(exchange);
            if (marker == 1) {
                rejectedAttempts.incrementAndGet();
                respond(exchange, 401, "application/json", "{\"message\":\"unauthorized\"}");
                return;
            }
            String label = "u" + marker;
            respond(exchange, 200, "text/event-stream",
                finalEvent(1, 0, 800, label, words(label, 0, 800)));
        });
        DashScopeAsrProvider nonRetryableProvider = provider(
            concurrentProperties(Duration.ofSeconds(5), 1, 2, 2), 44_000L
        );

        assertThatThrownBy(() -> nonRetryableProvider.transcribe(
            new AudioSource(createTaggedWav("non-retryable.wav", 2), 49),
            new AnalysisTelemetryContext(402L, 11L, 1, 0)
        )).isInstanceOfSatisfying(VideoAgentException.class, exception ->
            assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_PROVIDER_REJECTED)
        );
        assertThat(rejectedAttempts.get()).isEqualTo(1);
    }

    @Test
    void shouldRunSequentiallyWhenMaxConcurrencyIsOne() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        startConcurrentServer(4, exchange -> {
            int active = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(active, Math::max);
            try {
                int marker = readMarkerByte(exchange);
                Thread.sleep(30);
                String label = "s" + marker;
                respond(exchange, 200, "text/event-stream",
                    finalEvent(1, 0, 800, label, words(label, 0, 800)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                respond(exchange, 500, "application/json", "{}");
            } finally {
                inFlight.decrementAndGet();
            }
        });
        Path audio = createTaggedWav("sequential-cap.wav", 3);
        DashScopeAsrProvider sequential = provider(concurrentProperties(Duration.ofSeconds(5), 1, 4, 0), 44_000L);

        TranscriptionResult result = sequential.transcribe(
            new AudioSource(audio, 49),
            new AnalysisTelemetryContext(202L, 8L, 1, 0)
        );

        assertThat(maxInFlight.get()).isEqualTo(1);
        assertThat(result.segments().stream().map(TranscriptSegment::text).reduce("", String::concat))
            .isEqualTo("s1s2s3");
        assertMonotonic(result.segments());
        assertNoGeneratedChunkDirectory();
    }

    @Test
    void shouldExhaustChunkRetriesAndPropagateRetryableFailure() throws Exception {
        AtomicInteger chunk2Attempts = new AtomicInteger();
        startConcurrentServer(4, exchange -> {
            int marker = readMarkerByte(exchange);
            if (marker == 2) {
                chunk2Attempts.incrementAndGet();
                exchange.getResponseHeaders().set("Retry-After", "0");
                respond(exchange, 503, "application/json", "{\"message\":\"unavailable\"}");
                return;
            }
            String label = "e" + marker;
            respond(exchange, 200, "text/event-stream",
                finalEvent(1, 0, 800, label, words(label, 0, 800)));
        });
        Path audio = createTaggedWav("retry-exhausted.wav", 2);
        DashScopeAsrProvider retryingProvider = provider(
            concurrentProperties(Duration.ofSeconds(5), 1, 2, 1), 44_000L
        );

        assertThatThrownBy(() -> retryingProvider.transcribe(
            new AudioSource(audio, 49),
            new AnalysisTelemetryContext(4021L, 11L, 1, 0)
        )).isInstanceOfSatisfying(VideoAgentException.class, exception ->
            assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_REQUEST_FAILED)
        );
        assertThat(chunk2Attempts.get()).isEqualTo(2);
        assertNoGeneratedChunkDirectory();
    }

    @Test
    void shouldFailFastAndCancelQueuedChunksWithoutRetryingCancelledInFlightRequests() throws Exception {
        AtomicInteger totalRequests = new AtomicInteger();
        ConcurrentHashMap<Integer, AtomicInteger> perChunkRequests = new ConcurrentHashMap<>();
        CountDownLatch slowChunkStarted = new CountDownLatch(1);
        startConcurrentServer(8, exchange -> {
            totalRequests.incrementAndGet();
            int marker = readMarkerByte(exchange);
            perChunkRequests.computeIfAbsent(marker, ignored -> new AtomicInteger()).incrementAndGet();
            if (marker == 1) {
                try {
                    slowChunkStarted.await(500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                respond(exchange, 401, "application/json", "{\"message\":\"unauthorized\"}");
                return;
            }
            slowChunkStarted.countDown();
            try {
                Thread.sleep(600);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            String label = "f" + marker;
            try {
                respond(exchange, 200, "text/event-stream",
                    finalEvent(1, 0, 800, label, words(label, 0, 800)));
            } catch (IOException ignored) {
                // Client cancelled the in-flight HTTP/1.1 connection as expected.
            }
        });
        Path audio = createTaggedWav("fail-fast.wav", 6);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        DashScopeAsrProvider failFastProvider = provider(
            concurrentProperties(Duration.ofSeconds(5), 2, 4, 1), 44_000L, new AiUsageMetrics(meterRegistry)
        );

        assertThatThrownBy(() -> failFastProvider.transcribe(
            new AudioSource(audio, 49),
            new AnalysisTelemetryContext(403L, 12L, 1, 0)
        )).isInstanceOfSatisfying(VideoAgentException.class, exception ->
            assertThat(exception.errorCode()).isEqualTo(ErrorCode.ASR_PROVIDER_REJECTED)
        );
        assertThat(slowChunkStarted.getCount()).isZero();
        assertThat(perChunkRequests.values()).allSatisfy(count -> assertThat(count.get()).isEqualTo(1));
        assertThat(totalRequests.get()).isLessThan(6);
        assertThat(meterRegistry.find("videoagent.ai.provider.requests")
            .tag("stage", "asr")
            .tag("error_category", "ASR_REQUEST_FAILED")
            .counter()).isNull();
        assertNoGeneratedChunkDirectory();
    }

    @Test
    void shouldReportMonotonicChunkProgressAndAbortRemainingChunksWhenListenerFails() throws Exception {
        startConcurrentServer(8, exchange -> {
            int marker = readMarkerByte(exchange);
            try {
                Thread.sleep(marker == 1 ? 60 : 10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            String label = "p" + marker;
            respond(exchange, 200, "text/event-stream",
                finalEvent(1, 0, 800, label, words(label, 0, 800)));
        });
        Path audio = createTaggedWav("progress-monotonic.wav", 4);
        DashScopeAsrProvider progressProvider = provider(
            concurrentProperties(Duration.ofSeconds(5), 2, 4, 0), 44_000L
        );
        List<String> progressEvents = new CopyOnWriteArrayList<>();

        progressProvider.transcribe(
            new AudioSource(audio, 49),
            new AnalysisTelemetryContext(404L, 13L, 1, 0),
            (completed, total) -> progressEvents.add(completed + "/" + total)
        );

        assertThat(progressEvents).containsExactly("1/4", "2/4", "3/4", "4/4");

        stopServer();
        AtomicInteger abortRequests = new AtomicInteger();
        ConcurrentHashMap<Integer, AtomicInteger> perChunkAbortRequests = new ConcurrentHashMap<>();
        CountDownLatch slowAbortStarted = new CountDownLatch(1);
        startConcurrentServer(8, exchange -> {
            abortRequests.incrementAndGet();
            int marker = readMarkerByte(exchange);
            perChunkAbortRequests.computeIfAbsent(marker, ignored -> new AtomicInteger()).incrementAndGet();
            if (marker == 1) {
                try {
                    slowAbortStarted.await(500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                respond(exchange, 200, "text/event-stream",
                    finalEvent(1, 0, 800, "a1", words("a1", 0, 800)));
                return;
            }
            slowAbortStarted.countDown();
            try {
                Thread.sleep(600);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            String label = "a" + marker;
            try {
                respond(exchange, 200, "text/event-stream",
                    finalEvent(1, 0, 800, label, words(label, 0, 800)));
            } catch (IOException ignored) {
                // Client cancelled the in-flight HTTP/1.1 connection as expected.
            }
        });
        SimpleMeterRegistry abortRegistry = new SimpleMeterRegistry();
        DashScopeAsrProvider abortingProvider = provider(
            concurrentProperties(Duration.ofSeconds(5), 2, 4, 1), 44_000L, new AiUsageMetrics(abortRegistry)
        );
        RuntimeException fencingLost = new IllegalStateException("fencing lost");

        assertThatThrownBy(() -> abortingProvider.transcribe(
            new AudioSource(createTaggedWav("progress-abort.wav", 6), 49),
            new AnalysisTelemetryContext(405L, 13L, 1, 0),
            (completed, total) -> {
                if (completed == 1) {
                    throw fencingLost;
                }
            }
        )).isSameAs(fencingLost);
        assertThat(slowAbortStarted.getCount()).isZero();
        assertThat(perChunkAbortRequests.values()).allSatisfy(count -> assertThat(count.get()).isEqualTo(1));
        assertThat(abortRequests.get()).isLessThan(6);
        assertThat(abortRegistry.get("videoagent.ai.logical.calls")
            .tag("stage", "asr")
            .tag("outcome", "aborted")
            .tag("error_category", "ASR_LISTENER_ABORTED")
            .counter().count()).isEqualTo(1.0d);
        assertThat(abortRegistry.find("videoagent.ai.logical.calls")
            .tag("stage", "asr")
            .tag("error_category", "ASR_RESPONSE_INVALID")
            .counter()).isNull();
        assertThat(abortRegistry.find("videoagent.ai.provider.requests")
            .tag("stage", "asr")
            .tag("error_category", "ASR_REQUEST_FAILED")
            .counter()).isNull();
        assertNoGeneratedChunkDirectory();
    }

    private void startConcurrentServer(int threads, ExchangeHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(threads));
        server.createContext(GENERATION_PATH, exchange -> handler.handle(exchange));
        server.start();
    }

    private int readMarkerByte(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String dataUri = objectMapper.readTree(body).path("input").path("messages").get(0)
            .path("content").get(0).path("input_audio").path("data").asText();
        byte[] wav = Base64.getDecoder().decode(dataUri.substring(dataUri.indexOf(',') + 1));
        return wav[44] & 0xFF;
    }

    private Path createTaggedWav(String filename, int seconds) throws Exception {
        int sampleRate = 16_000;
        int bytesPerSecond = sampleRate * 2;
        byte[] pcm = new byte[bytesPerSecond * seconds];
        for (int second = 0; second < seconds; second++) {
            Arrays.fill(pcm, second * bytesPerSecond, (second + 1) * bytesPerSecond, (byte) (second + 1));
        }
        AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
        Path output = tempDirectory.resolve(filename);
        try (AudioInputStream stream = new AudioInputStream(
            new ByteArrayInputStream(pcm),
            format,
            (long) sampleRate * seconds
        )) {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, output.toFile());
        }
        return output;
    }

    private void assertNoGeneratedChunkDirectory() throws IOException {
        try (var files = Files.list(tempDirectory)) {
            assertThat(files.map(path -> path.getFileName().toString()))
                .noneMatch(name -> name.startsWith("asr-chunks-"));
        }
    }

    private AsrProviderProperties properties(Duration timeout, String baseUrl) {
        return properties(timeout, baseUrl, List.of());
    }

    private AsrProviderProperties properties(Duration timeout, String baseUrl, List<String> languageHints) {
        return new AsrProviderProperties(
            "dashscope",
            TEST_CREDENTIAL,
            "fun-asr-flash-2026-06-15",
            baseUrl,
            timeout,
            languageHints
        );
    }

    private JsonNode requestForHints(List<String> languageHints) throws Exception {
        if (server != null) {
            stopServer();
            server = null;
        }
        AtomicReference<String> requestBody = new AtomicReference<>();
        startServer(exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "text/event-stream", finalEvent(
                1, 0, 1_000, "word", words("word", 0, 1_000)
            ));
        });

        provider(Duration.ofSeconds(3), languageHints)
            .transcribe(new AudioSource(createWav("language-hints.wav", 2)));
        return objectMapper.readTree(requestBody.get());
    }

    private void startServer(ExchangeHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(GENERATION_PATH, exchange -> handler.handle(exchange));
        server.start();
    }

    private void respond(
        HttpExchange exchange,
        int status,
        String responseContentType,
        String body
    ) throws IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", responseContentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private String finalEvent(long sentenceId, long beginMs, long endMs, String text, String words) {
        return """
            event:result
            data:{"output":{"sentence":{"sentence_id":%d,"sentence_end":true,"begin_time":%d,"end_time":%d,"text":"%s","words":[%s]}}}

            """.formatted(sentenceId, beginMs, endMs, text, words);
    }

    private String finalEventWithoutWords(long sentenceId, long beginMs, long endMs, String text) {
        return """
            event:result
            data:{"output":{"sentence":{"sentence_id":%d,"sentence_end":true,"begin_time":%d,"end_time":%d,"text":"%s"}}}

            """.formatted(sentenceId, beginMs, endMs, text);
    }

    private String words(Object... values) {
        if (values.length % 3 != 0) {
            throw new IllegalArgumentException("word values must be text, beginMs, endMs triples");
        }
        StringBuilder result = new StringBuilder();
        for (int index = 0; index < values.length; index += 3) {
            if (!result.isEmpty()) {
                result.append(',');
            }
            result.append("{\"text\":\"")
                .append(values[index])
                .append("\",\"begin_time\":")
                .append(values[index + 1])
                .append(",\"end_time\":")
                .append(values[index + 2])
                .append(",\"punctuation\":\"\",\"fixed\":true}");
        }
        return result.toString();
    }

    private String cumulativeWords(int count, int[] cumulativeCounts, long[] cumulativeEnds) {
        StringBuilder result = new StringBuilder();
        int previousCount = 0;
        long previousEnd = 1_280L;
        int written = 0;
        for (int group = 0; group < cumulativeCounts.length && written < count; group++) {
            int groupCount = cumulativeCounts[group] - previousCount;
            long groupEnd = cumulativeEnds[group];
            for (int offset = 0; offset < groupCount && written < count; offset++) {
                long beginMs = previousEnd + (groupEnd - previousEnd) * offset / groupCount;
                long endMs = previousEnd + (groupEnd - previousEnd) * (offset + 1) / groupCount;
                if (!result.isEmpty()) {
                    result.append(',');
                }
                result.append("{\"text\":\"w\",\"begin_time\":")
                    .append(beginMs)
                    .append(",\"end_time\":")
                    .append(endMs)
                    .append(",\"punctuation\":\"\",\"fixed\":true}");
                written++;
            }
            previousCount = cumulativeCounts[group];
            previousEnd = groupEnd;
        }
        return result.toString();
    }

    private String cumulativeLongWords(int count, int prefixCount, long prefixEndMs, long endMs) {
        StringBuilder result = new StringBuilder();
        for (int index = 0; index < count; index++) {
            long beginMs;
            long wordEndMs;
            if (index < prefixCount) {
                beginMs = prefixEndMs * index / prefixCount;
                wordEndMs = prefixEndMs * (index + 1) / prefixCount;
            } else {
                int suffixCount = count - prefixCount;
                int suffixIndex = index - prefixCount;
                beginMs = prefixEndMs + (endMs - prefixEndMs) * suffixIndex / suffixCount;
                wordEndMs = prefixEndMs + (endMs - prefixEndMs) * (suffixIndex + 1) / suffixCount;
            }
            if (!result.isEmpty()) {
                result.append(',');
            }
            result.append("{\"text\":\"w\",\"begin_time\":")
                .append(beginMs)
                .append(",\"end_time\":")
                .append(wordEndMs)
                .append(",\"punctuation\":\"\",\"fixed\":true}");
        }
        return result.toString();
    }

    private void assertMonotonic(List<TranscriptSegment> segments) {
        for (int index = 1; index < segments.size(); index++) {
            TranscriptSegment previous = segments.get(index - 1);
            TranscriptSegment current = segments.get(index);
            assertThat(current.startMs()).isGreaterThanOrEqualTo(previous.startMs());
            assertThat(current.endMs()).isGreaterThanOrEqualTo(previous.endMs());
        }
    }

    private Path createWav(String filename, int seconds) throws Exception {
        int sampleRate = 16_000;
        byte[] pcm = new byte[sampleRate * seconds * 2];
        AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
        Path output = tempDirectory.resolve(filename);
        try (AudioInputStream stream = new AudioInputStream(
            new ByteArrayInputStream(pcm),
            format,
            sampleRate * seconds
        )) {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, output.toFile());
        }
        return output;
    }

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
