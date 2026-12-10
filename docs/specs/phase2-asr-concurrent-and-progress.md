# VideoAgent 阶段 2 迭代规格书：长视频 ASR 有界并发分片转写 + 分片级 SSE 进度推送

> **目标**：解决长视频分析中串行 ASR 耗时占比过高（42 分钟视频 13 分片串行耗时 `166,019 ms`，占全流程 `83.1%`）以及转写期间前端进度长期停滞在 `70%` 的体验痛点。在不改变字幕合并语义与既有重试/租约状态机的前提下，实现有界并发分片转写、单片轻量重试与 fail-fast 取消，以及 `35% → 74%` 的分片级 DB + Redis + SSE 实时进度推送。

---

## 0. 影响面与红线边界（严格遵守）

### 允许修改范围
- 后端：`com.videoagent.asr.*`、`com.videoagent.analysis.consumer.AnalysisTaskProcessor`、`application.yml`、`.env.example`、`README.md`（收尾同步）及对应单元测试。
- 前端：**无需改动前端业务代码**（现有 `AnalysisStatusCard.vue` 与 `useAnalysisEvents.ts` 已直接渲染服务端推送的 `progress` 与 `message`）。

### 严禁修改范围（红线）
- **严禁触碰**：`auth/`、`security/`、`upload/`、`storage/`、`outbox/`、`rag/`、`agent/`、`summary/`、`video/`、`transcript/`、`frontend/`（保护工作区现有未提交前端改动与本地草稿）。
- **严禁修改数据库结构**：不得修改或新增 `db/migration/V1–V17` 任何脚本，不得删改 `videoId=376` 等存量视频与分析数据。
- **严禁破坏既有可靠性契约**：
  - 保留 `processing_generation` fencing token 校验与租约心跳机制，绝不允许已失去 fencing 的 worker 继续执行剩余分片或覆盖状态；
  - 保留严格按分片索引 `0..N-1` 顺序合并全局词级时间线及既有 `validateGlobalTimeline`、`TranscriptEvidenceSegmenter`、`AsrResultValidator` 校验；
  - 严禁将任何真实 API Key / 密码写入代码、测试或文档。
- **Git 纪律**：执行过程中不得 `git push`；未获人工确认前不自动 `git commit`。

---

## 1. Problem Statement

在当前分析流水线中，长视频经过 FFmpeg 提取音频并由 `PcmWavAudioChunker` 拆分为多个 WAV 分片后，ASR 阶段按串行循环逐片请求外部模型（DashScope）。对一个 42 分钟（13 分片）的长视频，仅 ASR 阶段就耗时 `166,019 ms`（占全流程 `83.1%`），且在整个 2 分 46 秒的转写期间，进度条从 `35%` 一次性跳到 `70%` 后完全静止，用户无法感知处理进展。

## 2. Solution

1. **有界并发分片转写**：在保持单分片和全局词级时间线严格顺序合并不变的前提下，对多分片音频引入「单任务并发上限 + 全实例全局并发上限」双层有界并发执行，显著缩短长视频 ASR 墙钟耗时；支持将并发度配置为 `1` 一键退回纯串行。
2. **单片轻量重试与快速失败**：对单个分片遇到的可重试错误（HTTP 429 / 5xx / 网络超时）执行有限次退避重试（遵从 `Retry-After`）；若单片重试耗尽或遇到不可重试错误（如 401/400/响应无效），立即 fail-fast 取消同任务其余排队/在途分片，由现有任务级重试协调器接管。
3. **分片级实时进度推送**：在 `TRANSCRIBING` 阶段，从 `35%` 按已完成分片数单调平滑推进至 `74%`（`35 + floor(completedChunks * 39 / totalChunks)`），文案附带 `(completed/total)`，并同步执行带 fencing token 校验的数据库更新、Redis 缓存更新与 SSE 广播；一旦检测到 fencing 失效立即中止剩余分片。

---

## 3. User Stories

1. 作为上传长视频的用户，我希望 40 分钟以上的长视频在 AI 分析转写阶段能显著提速（从近 3 分钟压缩至 1 分钟以内），从而更快进入阅读总结与问答阶段。
2. 作为等待分析完成的用户，我希望在转写阶段看到进度条平滑增长并显示分片进展（如 `正在生成带时间戳字幕（4/13）`），而不是长时间卡在固定百分比怀疑系统假死。
3. 作为中途刷新页面的用户，我希望刷新后通过状态查询接口仍能看到最新的分片转写进度，而不仅依赖 SSE 连接。
4. 作为平台维护者，我希望单任务与全实例的 ASR 并发数都受配置上限控制，避免多用户并发分析时把上游 API 配额打满触发大面积限流。
5. 作为平台维护者，我希望在遇到上游限流或异常时，能通过把并发配置调为 `1` 立即无代码改动地回退到串行模式。
6. 作为平台维护者，我希望单个分片遇到瞬时 429 或超时时先原地退避重试 1 次，避免因最后一片偶发抖动而白费前面已完成的全部转写调用。
7. 作为平台维护者，我希望某一片确认不可恢复或当前 worker 失去 fencing token 时，其余排队或在途分片被立即取消，不浪费外部 API 费用。
8. 作为平台维护者，我希望多分片并发转写产出的字幕时间线、文本内容和分句结果与串行模式完全等价，不出现乱序、时间倒退或丢句。

---

## 4. Implementation Decisions

### 4.1 配置项扩展（向后兼容）
- 在 `AsrProviderProperties`（前缀 `videoagent.ai.asr`）新增 3 个可选配置项，并提供安全默认值与参数边界校验，同时保留旧构造器重载保证现有单测零破坏：
  - `maxConcurrency`（环境变量 `ASR_MAX_CONCURRENCY`，默认 `4`，合法范围 `1..16`）：单个长视频任务内最大并发分片数；设为 `1` 时走纯串行路径。
  - `globalMaxConcurrency`（环境变量 `ASR_GLOBAL_MAX_CONCURRENCY`，默认 `8`，合法范围 `1..32`，且不得小于 `maxConcurrency`）：跨任务共享的全局并发信号量上限。
  - `chunkMaxRetries`（环境变量 `ASR_CHUNK_MAX_RETRIES`，默认 `1`，合法范围 `0..3`）：单个分片遇到可重试错误时的原地最大重试次数。
- 同步更新 `application.yml` 与 `.env.example`。

### 4.2 进度回调接口扩展（最小侵入、零破坏）
- 在 `AsrProvider` 中新增带分片进度监听器的 `default` 重载方法（接收函数式回调 `AsrProgressListener.onChunkCompleted(int completedChunks, int totalChunks)`），现有两参/单参 `transcribe` 方法保持兼容。
- 现有 `MockAsrProvider`、`GroqAsrProvider` 无需强制改动，自动继承默认实现。

### 4.3 DashScope 多分片有界并发执行与顺序合并
- **双层并发边界**：
  - 全实例共享一个全局 `Semaphore(globalMaxConcurrency)`；
  - 每次多分片任务持有任务级 `Semaphore(maxConcurrency)`，并使用 Java 21 虚拟线程执行器配合 `ExecutorCompletionService` 提交分片任务，`try-with-resources` 确保执行器自动回收、零线程泄漏。
  - 当 `maxConcurrency == 1` 时直接串行执行（同样支持单片重试与分片进度回调）。
- **HTTP 客户端可中断性**：
  - 使用 JDK 原生 `HttpClient`（显式 `HTTP_1_1` 保持与原 `HttpURLConnection` 协议一致）构建 `JdkClientHttpRequestFactory`，使 `Future.cancel(true)` 在 fail-fast 或 fencing 失效时能够真正中断在途请求，而不会傻等到超时结束。
- **单片轻量退避重试**：
  - 仅对可重试错误（`ASR_TIMEOUT`、`ASR_REQUEST_FAILED` 含 429/5xx）按 `chunkMaxRetries` 重试；优先遵从响应头 `Retry-After`（加封顶保护，如不超过 `10s`），否则采用短指数退避（如初始 `500ms` 起，测试可注入零延迟退避策略以防单测变慢）。
  - 对不可重试错误（如 `ASR_PROVIDER_REJECTED` 400/401/403、`ASR_RESPONSE_INVALID`、`ASR_INPUT_TOO_LARGE`）直接失败不重试。
- **主线程顺序收割与 fail-fast 取消**：
  - 主线程通过 `CompletionService.take()` 依次收割已完成的分片：
    1. 将分片证据写入按 `chunk.index()` 定位的定长数组；
    2. 递增已完成计数 `completed`，在主线程同步调用 `progressListener.onChunkCompleted(completed, totalChunks)`（保证进度严格单调、零并发写冲突）；
    3. 任一分片失败或进度回调抛出异常（如 `FencingLostException`）时，立即 `cancel(true)` 取消同任务所有未完成 `Future` 并抛出原异常。
  - 全部完成后严格按索引 `0..totalChunks-1` 顺序调用既有的 `appendGlobalTimedWords`、`validateGlobalTimeline`、`evidenceSegmenter.refineWithDiagnostics` 与 `validator.validate`。
- **可观测日志**：
  - 保持现有 `event=ai.provider_request`（每片/每次请求）和 `event=ai.logical_call`（总墙钟耗时）结构不变，并在 `event=ai.logical_call` 保持向后兼容，可补充 `chunkCount` 与 `concurrency` 字段便于直接对比加速效果。

### 4.4 分析流水线分片级进度映射与 Fencing 联动
- 在 `AnalysisTaskProcessor` 中：
  - 音频提取完成（`35%`）后进入 `TRANSCRIBING` 阶段，初始进度定为 `35%`（不再直接跳到 `70%`）；
  - 向 `asrProvider.transcribe(...)` 传入进度回调：收到 `(completed, total)` 时计算 `progress = 35 + (completed * 39) / total`（范围 `35..74`，单调不减），文案格式为 `正在生成带时间戳字幕（completed/total）`（单分片 `total <= 1` 时保持默认阶段文案）；
  - 每次回调通过带 `processing_generation` 条件的 `updateProcessingProgress` 落库并发布 `AnalysisProgressSnapshot`（写 Redis + 推 SSE），若返回 `0` 则抛出 `FencingLostException`，立刻触发 ASR fail-fast 取消其余分片；
  - ASR 完成后推进至 `TRANSCRIPT_SAVED(75%)`，后续 `SUMMARIZING(85%)` → `SAVING(95%)` → `INDEXING(97%)` → `INDEX_SAVED(99%)` → `DONE(100%)` 保持不变。

---

## 5. Testing Decisions

- **测试原则**：只测可观测外部行为（并发度上限、乱序完成但结果严格有序、单片重试成功/耗尽、fail-fast 取消在途分片、进度单调递增与 fencing 熔断），不耦合内部私有方法或具体线程名。
- **测试接缝（Seams）**：
  1. `DashScopeAsrProvider` + 本地多线程 `HttpServer`（延续现有 `DashScopeAsrProviderTest` 风格）：
     - 验证多分片确实并发执行，且同时在途请求数严格不超过 `maxConcurrency`；
     - 验证多任务同时调用同一 Provider 时，总在途请求数严格不超过 `globalMaxConcurrency`；
     - 验证后片先返回（乱序完成）时，最终合并输出的字幕片段严格按时间轴递增、内容与串行一致；
     - 验证 `maxConcurrency=1` 时退回纯串行（最大并发=1）；
     - 验证某片首次返回 `429` 或 `503` 时原地重试 1 次后整体成功；不可重试错误（如 `401`）不重试；
     - 验证某片最终失败时立即 fail-fast 取消其余排队分片，不再继续发出剩余请求；
     - 验证进度回调严格按 `1..N` 单调递增触发，且当回调抛异常（模拟 fencing 失效）时立即中止剩余分片。
  2. `AnalysisTaskProcessor`（延续现有 `AnalysisTaskProcessorTest` 风格）：
     - 验证 `TRANSCRIBING` 阶段从 `35%` 起步，随 ASR 分片回调平滑推进至 `35..74%`，消息包含 `(completed/total)`，并最终到达 `TRANSCRIPT_SAVED(75%)`；
     - 验证当某个分片进度回写触发 fencing 丢失（`updateProcessingProgress` 返回 `0`）时，任务立即安全停止且不标记 `FAILED` 或继续后续阶段。
  3. `AsrProviderPropertiesTest`：验证默认值及非法边界值（并发度 `<=0`、`global < max`、重试次数越界）拦截。

---

## 6. Out of Scope

- 不修改前端 Vue 组件、样式或 SSE 协议字段；
- 不新增跨进程/分布式限流器（如 Redis 全局并发锁）或分片级断点续传表；
- 不改造 `GroqAsrProvider` 的分片并发（当前线上使用 DashScope）；
- 不包含第 3 步的 Prometheus / Grafana 大盘与日志滚动落盘。

---

## 7. Further Notes（优化前后真实对比基线）

- 基线视频：`videoId=376`、`userId=33`、`taskId=246`（42 分钟 / 13 分片）
  - 串行 ASR：`166,019 ms`（单片 `10.1s–14.4s`）
  - Summary：`30,082 ms`
  - Embedding（50 chunks）：`3,630 ms`
  - 全流程合计：`199,731 ms`（~3 分 20 秒）
- 验收时使用新测试账号重新上传同一 42 分钟视频文件跑全流程，不触碰 `videoId=376` 存量数据，直接对比 `event=ai.logical_call stage=asr` 耗时与前端分片级进度条表现。
