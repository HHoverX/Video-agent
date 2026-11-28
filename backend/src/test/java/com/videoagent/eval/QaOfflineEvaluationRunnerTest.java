package com.videoagent.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoagent.agent.config.AgentProperties;
import com.videoagent.agent.evidence.EvidenceNormalizer;
import com.videoagent.agent.memory.ConversationMemory;
import com.videoagent.agent.plan.RetrievalPlanValidator;
import com.videoagent.agent.planner.PlannerProviderConfiguration;
import com.videoagent.agent.planner.RuleBasedRetrievalRouter;
import com.videoagent.agent.qa.AgenticAnswerProviderConfiguration;
import com.videoagent.agent.service.AgenticVideoQaService;
import com.videoagent.agent.tool.AgenticToolExecutor;
import com.videoagent.rag.chunk.HeuristicTokenEstimator;
import com.videoagent.rag.chunk.TranscriptChunker;
import com.videoagent.rag.config.EmbeddingProperties;
import com.videoagent.rag.config.MilvusConfiguration;
import com.videoagent.rag.config.MilvusProperties;
import com.videoagent.rag.config.RagProperties;
import com.videoagent.rag.embedding.EmbeddingProviderConfiguration;
import com.videoagent.rag.repository.VideoRagIndexRepository;
import com.videoagent.rag.retrieval.ReciprocalRankFusion;
import com.videoagent.rag.retrieval.TranscriptRetriever;
import com.videoagent.rag.service.RagIndexService;
import com.videoagent.rag.vector.MilvusTranscriptStore;
import com.videoagent.summary.provider.SummaryProviderProperties;
import com.videoagent.summary.repository.VideoSummaryRepository;
import com.videoagent.summary.service.SummaryEvidenceResolver;
import com.videoagent.summary.service.SummaryResultValidator;
import com.videoagent.summary.service.VideoSummaryService;
import com.videoagent.telemetry.AiUsageMetrics;
import com.videoagent.transcript.repository.VideoTranscriptSegmentRepository;
import com.videoagent.video.repository.VideoRepository;
import com.videoagent.video.service.VideoOwnershipService;

import dev.langchain4j.model.openai.OpenAiChatModel;
import org.apache.ibatis.annotations.Mapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;

@EnabledIfEnvironmentVariable(named = "VIDEOAGENT_EVAL_RUN", matches = "true")
@ActiveProfiles("qa-offline-eval")
@SpringBootTest(classes = QaOfflineEvaluationRunnerTest.EvalConfiguration.class,
    webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "spring.flyway.enabled=false")
class QaOfflineEvaluationRunnerTest {
    @Autowired private AgenticVideoQaService qa;
    @Autowired private ObjectMapper mapper;
    @Autowired private Environment environment;
    @Autowired private SummaryProviderProperties llm;
    @MockitoBean private ConversationMemory conversationMemory;

    @Test
    void evaluate() throws Exception {
        long videoId = positiveId("VIDEOAGENT_EVAL_VIDEO_ID");
        long userId = positiveId("VIDEOAGENT_EVAL_USER_ID");
        Path dataset = Path.of(environment.getRequiredProperty("VIDEOAGENT_EVAL_DATASET"));
        List<EvalQuestion> questions = mapper.readValue(dataset.toFile(), new TypeReference<>() {});
        var scenarios = QaEvaluation.Scenario.configured(environment.getProperty("VIDEOAGENT_EVAL_SCENARIOS"));
        long toleranceMs = environment.getProperty("VIDEOAGENT_EVAL_TOLERANCE_MS", Long.class, 5_000L);
        EvalJudge judge = EvalJudge.create(environment.getProperty("VIDEOAGENT_EVAL_JUDGE_ENABLED"), mapper, this::judgeChat);
        var results = QaEvaluation.run(qa, videoId, userId, questions, scenarios, toleranceMs, judge);
        Path report = EvalReport.write(reportDirectory(), results, toleranceMs);
        System.out.println("QA evaluation report: " + report.toAbsolutePath());
    }

    static Path reportDirectory() {
        try {
            Path classesDir = Path.of(QaOfflineEvaluationRunnerTest.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
            Path targetDir = classesDir.getParent();
            if (targetDir != null && "target".equals(targetDir.getFileName().toString())) {
                return targetDir.resolve("eval-reports");
            }
        } catch (Exception ignored) {
            // Fall back to working directory resolution below.
        }
        return java.nio.file.Files.exists(Path.of("backend", "pom.xml"))
            ? Path.of("backend", "target", "eval-reports")
            : Path.of("target", "eval-reports");
    }

    private long positiveId(String name) {
        long value = environment.getRequiredProperty(name, Long.class);
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private UnaryOperator<String> judgeChat() {
        var builder = OpenAiChatModel.builder()
            .modelName(override("EVAL_JUDGE_MODEL", llm.model()))
            .apiKey(override("EVAL_JUDGE_API_KEY", llm.apiKey()))
            .temperature(0.0)
            .timeout(llm.timeout())
            .maxRetries(llm.maxRetries())
            .responseFormat("json_object");
        String baseUrl = override("EVAL_JUDGE_BASE_URL", llm.baseUrl());
        if (!baseUrl.isBlank()) {
            builder.baseUrl(baseUrl);
        }
        return builder.build()::chat;
    }

    private String override(String name, String fallback) {
        String value = environment.getProperty(name);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("qa-offline-eval")
    @EnableAutoConfiguration(excludeName = "org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration")
    @EnableConfigurationProperties({AgentProperties.class, RagProperties.class, EmbeddingProperties.class,
        MilvusProperties.class, SummaryProviderProperties.class})
    @MapperScan(basePackageClasses = {VideoRepository.class, VideoTranscriptSegmentRepository.class,
        VideoSummaryRepository.class, VideoRagIndexRepository.class}, annotationClass = Mapper.class)
    @Import({AgenticVideoQaService.class, AgenticToolExecutor.class, EvidenceNormalizer.class,
        RetrievalPlanValidator.class, RuleBasedRetrievalRouter.class, PlannerProviderConfiguration.class,
        AgenticAnswerProviderConfiguration.class, VideoOwnershipService.class, VideoSummaryService.class,
        SummaryEvidenceResolver.class, SummaryResultValidator.class, RagIndexService.class,
        TranscriptRetriever.class, ReciprocalRankFusion.class, TranscriptChunker.class,
        HeuristicTokenEstimator.class, MilvusConfiguration.class, MilvusTranscriptStore.class,
        EmbeddingProviderConfiguration.class, AiUsageMetrics.class})
    static class EvalConfiguration {}
}
