# VideoAgent 阶段 1 迭代规格书：QA/RAG 主链瘦身 + 离线自动化评测

> **目标**：把当前过于冗杂的双轨 QA 与重型会话压缩流程压成一条“一眼看透、3 分钟讲清”的主链，并补齐带消融对比与可开关 LLM-as-a-Judge 的轻量离线评测闭环，为后续面试展示与阶段 2（多模态抽帧 / 缓存与流式治理）打好干净底座。
>
> **实施策略**：严格拆分为 **Ticket 1（瘦身重构）** 与 **Ticket 2（离线评测）** 两步顺序执行，每一步完成后独立验证并通过测试。

---

## 0. 影响面与红线边界（严格遵守）

### 允许修改范围
- 后端：`com.videoagent.agent.*`、`com.videoagent.rag.*`（仅 QA/检索模式枚举与相关测试）、`com.videoagent.telemetry.*`（如有需要）、新增 `com.videoagent.eval.*`（或测试包下评测模块）、`application.yml`、`.env.example`、`README.md`（收尾同步）。
- 前端：`frontend/src/services/rag.ts` 及调用 `/qa` 或 `/qa/agentic` 的相关组件与前端单测。

### 严禁修改范围（红线）
- **严禁触碰**：`auth/`、`security/`、`upload/`、`storage/`、`analysis/`、`outbox/`、`media/`、`asr/`、`summary/`、`video/`、`transcript/`。
- **严禁修改数据库结构**：不得修改或新增 `db/migration/V1–V17` 任何脚本（`conversation_turn` 旧表保持原样，不删表）。
- **严禁降级安全边界**：
  - 必须保留 `ownershipService.requireOwned(videoId, userId)` 与 Milvus `userId + videoId` 强过滤；
  - 必须保留“LLM 只输出请求内 `Evidence ID`，最终时间戳由后端映射真实证据”的防伪造机制；
  - 严禁将任何真实 API Key / 密码写入代码、测试或报告；不得修改或提交 `.env`。
- **Git 纪律**：执行过程中不得 `git push`；未获人工确认前不自动 `git commit`。

---

## 1. 目标架构（瘦身后唯一主链）

```text
POST /api/videos/{videoId}/qa
  → 1. 鉴权 + Video Ownership 校验
  → 2. 加载 Redis 滑动窗口记忆（最近 N 轮，失败静默降级为空）
  → 3. 混合路由（Hybrid Router）：
         ├─ 规则快路由命中时间点问题 → GET_TRANSCRIPT_BY_TIME（0 次额外 LLM）
         ├─ 规则快路由命中概览总结题 → GET_VIDEO_SUMMARY（0 次额外 LLM）
         └─ 其余复杂/语义/多轮追问 → LLM Planner（受控 3 工具，失败直接降级单次 SEARCH_TRANSCRIPT）
  → 4. 工具取证（MySQL 摘要 / MySQL 时间区间 / Milvus Dense+BM25+RRF）+ Evidence 去重截断
  → 5. 统一 Answer Synthesizer 生成答案 + Evidence ID（后端反查真实时间戳，无有效引用则严格拒答）
  → 6. Best-effort 写入 Redis 滑动窗口（RPUSH + LTRIM + EXPIRE）
```

---

## 2. Ticket 1：QA/RAG 主链瘦身 + 规则快路由 + Redis 滑动窗口

### 2.1 合并双轨 QA 为唯一主链
1. **统一 API 入口**：
   - 将唯一问答接口统一收口为 `POST /api/videos/{videoId}/qa`；
   - 统一返回结构包含：`answer`、`strategy`（如 `RULE_TIME` / `RULE_SUMMARY` / `LLM_PLANNER` / `FALLBACK_SEARCH`）、`toolsUsed`、`citations`（含 `sourceType`、`startMs`、`endMs`、`text`）；
   - 删除冗余的 `/api/videos/{videoId}/qa/agentic` Controller 路由（同步检查前端全部调用方，统一改为调 `POST /api/videos/{videoId}/qa`）。
2. **清理平行重复代码**：
   - 删除 M8.1 Basic QA 的平行链路：`VideoQaController`（若收口为统一 Controller）、旧 `com.videoagent.rag.service.VideoQaService`、`com.videoagent.rag.qa.*`（`LangChain4jQaAiService`、`LangChain4jVideoQaProvider`、`MockVideoQaProvider`、`QaProviderConfiguration`、`VideoQaAiResponse`、`VideoQaProvider`、`VideoQaRequest`、`VideoQaResult`）以及不再使用的旧 DTO；
   - 保持 `com.videoagent.rag.*` 职责单一：只负责 **分块（chunk）、Embedding、Milvus 存储与混合检索（Dense + BM25 + RRF）、索引生命周期（RagIndexService）**；
   - 当 LLM Planner 发生瞬时异常或返回非法 Plan 时，**不再跳转至另一套 Service**，直接在当前主链内降级为单次 `RetrievalAction.search(question)`（`strategy = FALLBACK_SEARCH`），继续走同一套取证、合成与 Citation 校验逻辑。

### 2.2 新增规则快路由（Rule-Based Fast Router）
1. 在调用 `RetrievalPlannerProvider` 前，新增轻量确定性组件 `RuleBasedRetrievalRouter`：
   - **前提守卫**：
     - 如果当前对话存在历史上下文且问题包含明显指代词（如“它、这个、刚才、上面那个、进一步、为什么这样说”等）→ **不走规则快路由**，直接交由 LLM Planner 结合历史消解指代；
     - 否则进入确定性规则匹配：
   - **规则 1（时间定位快路径 → `RULE_TIME`）**：
     - 匹配显式时间戳表达，例如：`MM:SS` / `HH:MM:SS`、`第 X 分(Y 秒)`、`X 分钟处/左右`、`开头/片头`（映射到 0ms，window 可适度放宽）、`结尾/最后`（若可获取视频最晚字幕 `endMs`）；
     - 提取出的时间点需过基本合法性边界校验（非负、window 不超过 `maxTimeWindowMs`），支持单问题提取最多 `maxToolCalls` 个时间点；
     - 命中后直接返回 `GET_TRANSCRIPT_BY_TIME` Action，**完全跳过 LLM Planner 调用**。
   - **规则 2（概览总结快路径 → `RULE_SUMMARY`）**：
     - 仅当 `context.hasSummary() == true` 且问题属于纯全局概览意图（例如“这个视频主要讲了什么”、“帮我总结一下”、“核心要点/大纲是什么”等），且不含明显时间词、对比词或局部细节追问词时；
     - 直接返回 `GET_VIDEO_SUMMARY` Action，**完全跳过 LLM Planner 调用**。
   - **兜底**：未命中规则时，调用现有 `RetrievalPlannerProvider` + `RetrievalPlanValidator`（`strategy = LLM_PLANNER`）。
2. 为 `RuleBasedRetrievalRouter` 编写覆盖正例、反例、边界值与多轮指代绕过场景的单元测试。

### 2.3 会话记忆瘦身为 Redis 滑动窗口
1. **删除异步滚动摘要与压缩相关全部代码**（约 13 个类）：
   - 删除 `ConversationCompactionService`、`ConversationCompactionScheduler`、`ThreadPoolConversationCompactionScheduler`、`ConversationCompactionConfiguration`、`ConversationCompactionExecutorProperties`、`ConversationMemoryMetrics`（如仅服务压缩可精简合并）；
   - 删除 `com.videoagent.agent.memory.summary.*` 整个包（5 个类）；
   - 删除 `ConversationRedisStore` 中的 token lock、snapshot 与 Lua 原子压缩提交逻辑。
2. **保留极简 Redis 滑动窗口实现**（2~3 个核心类）：
   - Key 设计：`videoagent:qa:memory:v3:{userId}:{videoId}`（Redis List，JSON 存 `ConversationTurn(question, answer)`）；
   - 写入：`RPUSH` 追加本轮 + `LTRIM -maxTurns -1`（默认 `maxTurns = 5`）+ `EXPIRE ttl`（默认 `24h`）；
   - 读取：`LRANGE 0 -1`，按 `maxContextChars`（默认 `4000`）从最新往回截取；
   - 容错降级：Redis 异常时捕获记录 warn 日志并返回空历史，绝不影响问答主流程；
   - Prompt 同步瘦身：`PlannerPrompt` 和 `AnswerPrompt` 移除废弃的 `conversationSummary` 字段，只保留 `conversationHistory`（仍声明为不可信上下文，仅用于指代消解）。
3. **配置同步**：
   - 清理 `application.yml` 与 `.env.example` 中废弃的 `AGENT_MEMORY_COMPACT_*`、`AGENT_MEMORY_MAX_SUMMARY_CHARS` 等配置，保留：
     - `AGENT_MEMORY_TTL`（默认 `24h`）
     - `AGENT_MEMORY_MAX_TURNS`（默认 `5`）
     - `AGENT_MEMORY_MAX_CONTEXT_CHARS`（默认 `4000`）

### Ticket 1 验收标准
- [ ] `POST /api/videos/{videoId}/qa` 统一承接全部问答请求，前端构建与测试通过；
- [ ] 规则快路由在时间题与总结题上验证 **0 次 Planner LLM 调用**，多轮指代题正确绕过规则交给 Planner；
- [ ] Planner 失败时直接在统一主链内降级为 `SEARCH_TRANSCRIPT` 并返回有效 Citation；
- [ ] Redis 会话记忆仅保留滑动窗口逻辑，Redis 不可用时问答正常降级返回；
- [ ] `backend`: `mvn test` 全绿；`frontend`: `npm test` & `npm run build` 全绿。

---

## 3. Ticket 2：轻量纯 Java 离线自动化评测（Eval + 可开关 LLM-as-a-Judge）

### 3.1 检索与路由的评测可观测钩子（最小侵入）
1. 在 `TranscriptRetriever` 中增加受控检索模式枚举 `RetrievalMode`：
   - `HYBRID_RRF`（线上默认，Dense + BM25 + RRF）
   - `DENSE_ONLY`（仅 Milvus Dense 向量）
   - `BM25_ONLY`（仅 Milvus BM25 词法）
   - 线上原有 `retrieve(...)` 方法默认委托 `HYBRID_RRF`，保持零破坏。
2. 在 QA 主链上提供内部可评测入口（或在问答调用上下文中支持传入评测选项 `QaEvalOptions`）：
   - 可指定 `RetrievalMode`（用于跑检索消融实验）；
   - 可指定是否禁用规则快路由 `disableRuleRouter`（用于跑“全走 LLM Planner vs 规则快路由”的延迟与调用次数对比）；
   - 返回内部诊断元信息：路由类型、实际取证列表（含 `startMs`/`endMs`）、本次问答逻辑 LLM 调用次数、总耗时 `durationMs`、以及估算输入/输出字符或 Token 数。

### 3.2 评测数据集规范（JSON）
在 `backend/src/test/resources/eval/` 下提供：
- `sample-eval-dataset.json`（含规范示例与 Mock 回归测试集）；
- `eval-dataset-template.json`（供后续填入 2~3 个真实长视频的 20~30 道题）。

每道评测题结构：
```json
{
  "id": "Q01",
  "category": "DETAIL_SEARCH",
  "question": "作者在讲 Milvus 索引时用了什么分词器？",
  "expectedTools": ["SEARCH_TRANSCRIPT"],
  "expectedTimeRanges": [{ "startMs": 180000, "endMs": 240000 }],
  "referencePoints": ["使用 jieba 分词器", "配合 lowercase 和 cnalphanumonly 过滤器"],
  "shouldRefuse": false
}
```
- `category` 枚举：`SUMMARY`、`TIME_LOOKUP`、`DETAIL_SEARCH`、`UNANSWERABLE`。

### 3.3 双层评测指标
#### Layer 1：确定性工程指标（默认开启，零额外费用）
1. **检索时间段命中率（`retrievalHitRate`）**：对标注了 `expectedTimeRanges` 的非拒答题，若召回的 Evidence 列表中有任意一条的时间范围 `[startMs, endMs]` 与任意预期时间段存在重叠（或允许可配置容差，如 `±5000ms`），记为命中；
2. **工具路由准确率（`toolAccuracy`）**：实际执行的 `toolsUsed` 集合是否包含/匹配 `expectedTools`；
3. **规则快路由命中率（`ruleFastPathRate`）**：走 `RULE_TIME` / `RULE_SUMMARY` 省掉 Planner 调用的比例；
4. **引用合法率（`citationValidityRate`）**：回答中所有 Citation 是否均有合法来源及有效时间边界（非 `SUMMARY` 类必须有 `startMs <= endMs`）；
5. **拒答准确率（`refusalAccuracy`）**：
   - `shouldRefuse == true` 时回答是否为标准拒答（`根据当前视频内容无法确定。`）；
   - `shouldRefuse == false` 时是否未发生误拒答；
6. **效率指标**：平均耗时 `avgLatencyMs`、P95 耗时 `p95LatencyMs`、平均逻辑 LLM 调用次数 `avgLlmCalls`、估算 Token 消耗。

#### Layer 2：LLM-as-a-Judge 语义评分（可开关，默认关闭）
- 环境变量门控：`VIDEOAGENT_EVAL_JUDGE_ENABLED=true`（默认 `false`）；
- 支持通过 `EVAL_JUDGE_MODEL`（可选，未设则复用 `LLM_MODEL`）与 `EVAL_JUDGE_BASE_URL` / `EVAL_JUDGE_API_KEY`（可选，未设则复用 `LLM_*`）指定裁判模型；
- 对每道题将 `question`、`referencePoints`、`retrievedEvidence`、`actualAnswer` 送入结构化 Judge Prompt，要求返回严格 JSON：
  - `faithfulness`（1~5，忠实度：是否严格基于检索证据、有无凭空编造）
  - `relevance`（1~5，相关性/完整性：是否答到 `referencePoints` 核心要点）
  - `reason`（不超过 80 字的简短中文评语）
- Judge 失败时记录单题 judge error，不中断整套评测。

### 3.4 离线评测执行入口与报告产物
1. **真实评测 Runner（门控执行，默认跳过）**：
   - 类名如 `QaOfflineEvaluationRunnerTest`（或 `QaOfflineEvaluationRunner`），严格由环境变量门控：`VIDEOAGENT_EVAL_RUN=true`（及视频 ID / 数据集路径参数 `VIDEOAGENT_EVAL_DATASET`、`VIDEOAGENT_EVAL_VIDEO_ID`、`VIDEOAGENT_EVAL_USER_ID`）；
   - 支持通过配置一次跑多组对比场景（例如 `HYBRID_RRF + RULE_ROUTER`、`DENSE_ONLY + RULE_ROUTER`、`BM25_ONLY + RULE_ROUTER`、`HYBRID_RRF + ALWAYS_PLANNER`）；
   - 跑完后自动在 `backend/target/eval-reports/eval-report-<timestamp>.md` 生成 Markdown 报告，包含：
     1. 策略对比汇总表（各项指标 + 平均延迟 + LLM 调用次数 + Judge 平均分）；
     2. 按题型（`SUMMARY` / `TIME_LOOKUP` / `DETAIL_SEARCH` / `UNANSWERABLE`）拆分准确率；
     3. Bad Case 明细表（问题、预期、实际路由、实际回答、失败原因/Judge 评语），用于后续持续优化。
2. **自动化单测（普通 `mvn test` 必跑，零费用）**：
   - 使用 Mock Provider 与 `sample-eval-dataset.json` 验证指标计算、消融对比汇总、Judge JSON 解析与降级、以及 Markdown 报告生成逻辑完全正确。

### Ticket 2 验收标准
- [ ] 普通 `mvn test` 全绿，且不触发任何真实 LLM / Embedding / Milvus 网络调用；
- [ ] Mock 评测单测完整覆盖 Layer 1 指标计算、Layer 2 Judge 开关与解析、以及 Markdown 报告输出；
- [ ] 提供清晰的一键运行命令（写入 `README.md` 测试章节），连接本地真实基础设施与真实视频即可一键产出消融对比报告。

---

## 4. 交付与收尾要求
- 同步更新 `README.md` 中的 QA 架构图、记忆说明、接口列表与评测运行命令，保持文档与源码 100% 一致；
- 最终交付前执行一次完整回归校验：
  - `backend`: `mvn test`
  - `frontend`: `npm test` 与 `npm run build`
  - 根目录：`git status` 与 `git diff --stat`（确认无 `.env`、密钥或红线目录改动）。
