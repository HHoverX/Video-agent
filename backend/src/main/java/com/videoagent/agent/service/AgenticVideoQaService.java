package com.videoagent.agent.service;

import com.videoagent.agent.context.AgenticQaContext;
import com.videoagent.agent.dto.AgenticCitation;
import com.videoagent.agent.dto.AgenticQaResponse;
import com.videoagent.agent.evidence.EvidenceItem;
import com.videoagent.agent.evidence.EvidenceNormalizer;
import com.videoagent.agent.memory.ConversationHistory;
import com.videoagent.agent.memory.ConversationMemory;
import com.videoagent.agent.memory.ConversationTurn;
import com.videoagent.agent.plan.RetrievalAction;
import com.videoagent.agent.plan.RetrievalPlan;
import com.videoagent.agent.plan.RetrievalPlanValidator;
import com.videoagent.agent.plan.RetrievalStrategy;
import com.videoagent.agent.plan.RetrievalTool;
import com.videoagent.agent.planner.RetrievalPlannerProvider;
import com.videoagent.agent.planner.RuleBasedRetrievalRouter;
import com.videoagent.agent.qa.AgenticAnswerProvider;
import com.videoagent.agent.qa.AgenticQaResult;
import com.videoagent.agent.tool.AgenticToolExecutor;
import com.videoagent.common.exception.ErrorCode;
import com.videoagent.common.exception.VideoAgentException;
import com.videoagent.rag.chunk.HeuristicTokenEstimator;
import com.videoagent.rag.chunk.TokenEstimator;
import com.videoagent.rag.entity.VideoRagIndexEntity;
import com.videoagent.rag.service.RagIndexService;
import com.videoagent.summary.service.VideoSummaryService;
import com.videoagent.telemetry.QaTelemetryContext;
import com.videoagent.telemetry.QaTelemetryRoute;
import com.videoagent.transcript.entity.VideoTranscriptSegmentEntity;
import com.videoagent.transcript.repository.VideoTranscriptSegmentRepository;
import com.videoagent.video.service.VideoOwnershipService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Agentic video QA: plan -> validate -> execute tools -> normalize evidence ->
 * synthesize -> validate citations. Ownership is enforced at the boundary and
 * every tool runs inside the server-bound context, so the LLM can never select
 * a user or video. Planner failures fall back to transcript search.
 */
@Service
public class AgenticVideoQaService {

    public static final String REFUSAL_ANSWER = "根据当前视频内容无法确定。";

    private static final TokenEstimator TOKEN_ESTIMATOR = new HeuristicTokenEstimator();

    private static final Logger log = LoggerFactory.getLogger(AgenticVideoQaService.class);

    private final VideoOwnershipService ownershipService;
    private final VideoTranscriptSegmentRepository segmentRepository;
    private final VideoSummaryService summaryService;
    private final RagIndexService ragIndexService;
    private final RetrievalPlannerProvider planner;
    private final RetrievalPlanValidator planValidator;
    private final AgenticToolExecutor toolExecutor;
    private final EvidenceNormalizer evidenceNormalizer;
    private final AgenticAnswerProvider answerProvider;
    private final RuleBasedRetrievalRouter ruleRouter;
    private final ConversationMemory conversationMemory;

    public AgenticVideoQaService(
        VideoOwnershipService ownershipService,
        VideoTranscriptSegmentRepository segmentRepository,
        VideoSummaryService summaryService,
        RagIndexService ragIndexService,
        RetrievalPlannerProvider planner,
        RetrievalPlanValidator planValidator,
        AgenticToolExecutor toolExecutor,
        EvidenceNormalizer evidenceNormalizer,
        AgenticAnswerProvider answerProvider,
        RuleBasedRetrievalRouter ruleRouter,
        ConversationMemory conversationMemory
    ) {
        this.ownershipService = ownershipService;
        this.segmentRepository = segmentRepository;
        this.summaryService = summaryService;
        this.ragIndexService = ragIndexService;
        this.planner = planner;
        this.planValidator = planValidator;
        this.toolExecutor = toolExecutor;
        this.evidenceNormalizer = evidenceNormalizer;
        this.answerProvider = answerProvider;
        this.ruleRouter = ruleRouter;
        this.conversationMemory = conversationMemory;
    }

    public AgenticQaResponse answerAgentic(long videoId, long userId, String question) {
        return answer(videoId, userId, question, null, null);
    }

    /** Runs one independent evaluation question without reading or writing conversation history. */
    public QaEvalResult answerForEvaluation(long videoId, long userId, String question, QaEvalOptions options) {
        Objects.requireNonNull(options);
        long startedAtNanos = System.nanoTime();
        EvalTrace trace = new EvalTrace();
        AgenticQaResponse response = answer(videoId, userId, question, options, trace);
        return new QaEvalResult(response, trace.evidence, trace.llmCalls,
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos),
            trace.inputTokens, trace.outputTokens);
    }

    private AgenticQaResponse answer(
        long videoId, long userId, String question, QaEvalOptions options, EvalTrace trace
    ) {
        long startedAtNanos = System.nanoTime();
        QaTelemetryContext telemetryContext = QaTelemetryContext.newRequest(videoId);
        boolean fallback = false;
        int toolActionCount = 0;
        int evidenceCount = 0;
        String outcome = "failure";
        String errorCategory = ErrorCode.INTERNAL_ERROR.name();
        try {
            ownershipService.requireOwned(videoId, userId);
            ConversationHistory history = options == null
                ? loadHistory(userId, videoId, telemetryContext) : ConversationHistory.empty();

            List<VideoTranscriptSegmentEntity> segments = segmentRepository.findLatestSuccessfulByVideoId(videoId);
            AgenticQaContext context = buildContext(videoId, userId, segments);
            telemetryContext = telemetryContext.withAnalysisTaskId(context.analysisTaskId());
            if (!context.hasTranscript() && !context.hasSummary()) {
                throw new VideoAgentException(ErrorCode.RAG_INDEX_NOT_READY);
            }
            Long latestEndMs = segments.stream()
                .map(VideoTranscriptSegmentEntity::getEndMs)
                .filter(Objects::nonNull)
                .max(Long::compareTo)
                .orElse(null);
            List<RetrievalAction> actions = options != null && options.disableRuleRouter()
                ? List.of() : ruleRouter.route(context, question, history, latestEndMs);
            RetrievalStrategy strategy;
            if (!actions.isEmpty()) {
                strategy = actions.getFirst().tool() == RetrievalTool.GET_TRANSCRIPT_BY_TIME
                    ? RetrievalStrategy.RULE_TIME : RetrievalStrategy.RULE_SUMMARY;
            } else {
                try {
                    if (trace != null) {
                        trace.llmCalls++;
                        trace.inputTokens += TOKEN_ESTIMATOR.estimateTokens(question)
                            + TOKEN_ESTIMATOR.estimateTokens(context.toString());
                    }
                    RetrievalPlan plan = planner.plan(context, question, history, telemetryContext);
                    if (trace != null && plan != null) {
                        trace.outputTokens += TOKEN_ESTIMATOR.estimateTokens(plan.toString());
                    }
                    planValidator.validate(plan, context);
                    actions = plan.actions().stream().distinct().toList();
                    strategy = RetrievalStrategy.LLM_PLANNER;
                } catch (RuntimeException plannerFailure) {
                    if (!isFallbackEligible(plannerFailure)) {
                        throw plannerFailure;
                    }
                    ErrorCode errorCode = plannerFailure instanceof VideoAgentException exception
                        ? exception.errorCode()
                        : ErrorCode.INTERNAL_ERROR;
                    log.warn("event=qa.planner.fallback requestId={} videoId={} errorCode={} exceptionClass={}",
                        telemetryContext.requestId(), videoId, errorCode, plannerFailure.getClass().getSimpleName());
                    actions = List.of(RetrievalAction.search(question));
                    strategy = RetrievalStrategy.FALLBACK_SEARCH;
                    fallback = true;
                }
            }

            List<String> toolsUsed = actions.stream().map(action -> action.tool().name()).toList();
            toolActionCount = toolsUsed.size();

            List<EvidenceItem> rawEvidence = options == null
                ? toolExecutor.execute(context, actions, telemetryContext)
                : toolExecutor.execute(context, actions, telemetryContext, options.retrievalMode());
            List<EvidenceItem> evidence = evidenceNormalizer.dedupeAndLimit(rawEvidence);
            evidenceCount = evidence.size();
            if (trace != null) {
                trace.evidence = evidence;
            }

            if (evidence.isEmpty()) {
                log.info("[requestId={}][userId={}][videoId={}][strategy={}][toolCount={}] no evidence; answering cannot-determine",
                    telemetryContext.requestId(), userId, videoId, strategy, toolsUsed.size());
                outcome = "success";
                errorCategory = "none";
                AgenticQaResponse response = new AgenticQaResponse(
                    REFUSAL_ANSWER,
                    strategy.name(),
                    toolsUsed,
                    List.of()
                );
                return options == null
                    ? rememberSuccessfulTurn(userId, videoId, question, response, telemetryContext) : response;
            }

            if (trace != null) {
                trace.llmCalls++;
                trace.inputTokens += TOKEN_ESTIMATOR.estimateTokens(question);
                for (EvidenceItem item : evidence) {
                    trace.inputTokens += TOKEN_ESTIMATOR.estimateTokens(item.evidenceId())
                        + TOKEN_ESTIMATOR.estimateTokens(item.text());
                }
            }
            AgenticQaResult result = answerProvider.synthesize(
                question, history, evidence, telemetryContext, toolActionCount);
            if (trace != null) {
                trace.outputTokens += TOKEN_ESTIMATOR.estimateTokens(result.toString());
            }
            Map<String, EvidenceItem> byId = new LinkedHashMap<>();
            for (EvidenceItem item : evidence) {
                byId.put(item.evidenceId(), item);
            }
            List<AgenticCitation> citations = resolveCitations(result.citationEvidenceIds(), byId);
            if (citations.isEmpty()) {
                outcome = "success";
                errorCategory = "none";
                AgenticQaResponse response = new AgenticQaResponse(
                    REFUSAL_ANSWER,
                    strategy.name(),
                    toolsUsed,
                    List.of()
                );
                return options == null
                    ? rememberSuccessfulTurn(userId, videoId, question, response, telemetryContext) : response;
            }

            log.info("[requestId={}][userId={}][videoId={}][strategy={}][toolCount={}][toolsUsed={}] agentic qa answered",
                telemetryContext.requestId(), userId, videoId, strategy, toolsUsed.size(), toolsUsed);
            outcome = "success";
            errorCategory = "none";
            AgenticQaResponse response = new AgenticQaResponse(
                result.answer(),
                strategy.name(),
                toolsUsed,
                citations
            );
            return options == null
                ? rememberSuccessfulTurn(userId, videoId, question, response, telemetryContext) : response;
        } catch (VideoAgentException exception) {
            errorCategory = exception.errorCode().name();
            throw exception;
        } finally {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
            log.info("event=ai.qa_request requestId={} videoId={} analysisTaskId={} route={} totalDurationMs={} outcome={} errorCategory={} fallback={} toolActionCount={} evidenceCount={}",
                telemetryContext.requestId(), telemetryContext.videoId(), telemetryContext.analysisTaskId(),
                QaTelemetryRoute.AGENTIC.value(), durationMs, outcome, errorCategory, fallback,
                toolActionCount, evidenceCount);
        }
    }

    private static final class EvalTrace {
        private List<EvidenceItem> evidence = List.of();
        private int llmCalls;
        private long inputTokens;
        private long outputTokens;
    }

    private AgenticQaContext buildContext(
        long videoId,
        long userId,
        List<VideoTranscriptSegmentEntity> segments
    ) {
        Long taskId = segments.isEmpty() ? null : segments.getFirst().getTaskId();
        boolean hasSummary = summaryService.getSummary(videoId, userId).isPresent();
        VideoRagIndexEntity index = ragIndexService.getStatus(videoId, userId, segments);
        String ragStatus = index == null ? null : index.getStatus();

        return new AgenticQaContext(
            userId,
            videoId,
            taskId,
            !segments.isEmpty(),
            hasSummary,
            ragStatus
        );
    }

    private ConversationHistory loadHistory(
        long userId,
        long videoId,
        QaTelemetryContext telemetryContext
    ) {
        try {
            return conversationMemory.load(userId, videoId, telemetryContext.requestId());
        } catch (RuntimeException exception) {
            log.warn("event=memory.load.failure requestId={} userId={} videoId={} exceptionClass={}",
                telemetryContext.requestId(), userId, videoId, exception.getClass().getSimpleName());
            return ConversationHistory.empty();
        }
    }

    private AgenticQaResponse rememberSuccessfulTurn(
        long userId,
        long videoId,
        String question,
        AgenticQaResponse response,
        QaTelemetryContext telemetryContext
    ) {
        try {
            conversationMemory.appendTurn(
                userId,
                videoId,
                new ConversationTurn(question, response.answer()),
                telemetryContext.requestId()
            );
        } catch (RuntimeException exception) {
            log.warn("event=memory.append.failure requestId={} userId={} videoId={} exceptionClass={}",
                telemetryContext.requestId(), userId, videoId, exception.getClass().getSimpleName());
        }
        return response;
    }

    private List<AgenticCitation> resolveCitations(
        List<String> evidenceIds,
        Map<String, EvidenceItem> byId
    ) {
        Set<String> dedup = new LinkedHashSet<>();
        List<AgenticCitation> citations = new ArrayList<>();
        if (evidenceIds == null) {
            return citations;
        }
        for (String id : evidenceIds) {
            if (id == null || !dedup.add(id)) {
                continue;
            }
            EvidenceItem item = byId.get(id);
            if (item == null) {
                continue;
            }
            citations.add(new AgenticCitation(
                item.sourceType().name(),
                item.startMs(),
                item.endMs(),
                item.text()
            ));
        }
        return citations;
    }

    private boolean isFallbackEligible(RuntimeException failure) {
        if (!(failure instanceof VideoAgentException exception)) {
            return false;
        }
        return exception.errorCode() == ErrorCode.AGENT_PLANNER_FAILED
            || exception.errorCode() == ErrorCode.INVALID_REQUEST;
    }
}
