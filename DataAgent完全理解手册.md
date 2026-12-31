# DataAgent 完全理解手册（v2 · 详尽版）

> 目标：从「能看懂」到「能讲透、能应对任何深挖」。
> 本手册三部分：**① 逐节点精读 ② 核心链路深度剖析 ③ 面试八股问答（40+ 问）**。
> 全部基于 `origin/main` 真实源码阅读，含我二次开发改动（ClickHouse + SQL 安全节点）的说明。

---

# 第一部分 · 逐节点精读

> 每个节点统一按「输入状态 → 干什么 → 输出状态 → 面试要点」拆解。
> 状态 key 见 `constant/Constant.java`，读取用 `StateUtil`，写回用 `return Map.of(KEY, value)`。

## 1. 意图识别 IntentRecognitionNode

- **输入**：`INPUT_KEY`（用户原始输入）、`MULTI_TURN_CONTEXT`（多轮上下文）
- **干什么**：调 LLM（`llmService.callUser(prompt, IntentRecognitionOutputDTO.class)`），
  用 `BeanOutputConverter` 把返回的 JSON 转成 `IntentRecognitionOutputDTO`（含 `classification` + `response`）
- **输出**：`INTENT_RECOGNITION_NODE_OUTPUT`；若是「闲聊或无关指令」且带 response，直接写 `FINAL_ANSWER`（短路）
- **面试要点**：
  - `BeanOutputConverter` 是 Spring AI 的**结构化输出**能力，让 LLM 返回 JSON 而非自由文本
  - 意图识别是「路由前置」——闲聊直接结束，避免走完整分析链路浪费 token

## 2. 证据召回 EvidenceRecallNode（371 行，最大节点）

- **干什么**：RAG 检索业务证据/术语库，为后续 SQL 生成提供业务背景
- **面试要点**：这是 RAG 增强 NL2SQL 准确率的第一道，检索「业务知识」而非「表结构」

## 3. Query 增强 QueryEnhanceNode

- **输入**：用户输入 + 证据
- **干什么**：改写/规范化问题，输出 `QueryEnhanceOutputDTO`（含 `canonicalQuery` 规范查询 + `expandedQueries` 扩展查询）
- **输出**：`QUERY_ENHANCE_NODE_OUTPUT`
- **面试要点**：**查询改写**是 RAG 的经典手段——把口语化问题改成适合检索/生成 SQL 的规范表达，`StateUtil.getCanonicalQuery()` 是后续所有节点的「标准输入」

## 4. Schema 召回 SchemaRecallNode

- **输入**：`QUERY_ENHANCE_NODE_OUTPUT` 的 canonicalQuery、`AGENT_ID`
- **干什么**：
  1. `agentDatasourceMapper.selectActiveDatasourceIdByAgentId()` 查该 Agent 的激活数据源
  2. `schemaService.getTableDocumentsByDatasource()` 向量召回相关表
  3. `getColumnDocumentsByTableName()` 再召回这些表的列
- **输出**：`TABLE_DOCUMENTS_FOR_SCHEMA_OUTPUT`（表文档）、`COLUMN_DOCUMENTS__FOR_SCHEMA_OUTPUT`（列文档）
- **面试要点**：
  - **两级召回**：先召回表，再召回表下的列，缩小检索空间
  - 无激活数据源 / 无相关表时，直接输出友好提示并**终止流程**（不硬跑）

## 5. 表关系推理 TableRelationNode

- **输入**：召回的表/列文档
- **干什么**：LLM 推理表间关系（外键/关联），输出 `SchemaDTO`
- **输出**：`TABLE_RELATION_OUTPUT`（SchemaDTO）、`DB_DIALECT_TYPE`
- **面试要点**：这是解决「多表 JOIN 复杂查询」的关键——LLM 需要知道表怎么关联才能生成正确的 JOIN

## 6. 可行性评估 FeasibilityAssessmentNode

- **干什么**：评估「这个问题能否用当前数据回答」
- **输出**：`FEASIBILITY_ASSESSMENT_NODE_OUTPUT`
- **路由**：不可行 → END（及时止损）；可行 → Planner
- **面试要点**：**提前判可行**，避免生成一堆注定失败的 SQL

## 7. 规划器 PlannerNode

- **输入**：canonicalQuery、schema（SchemaDTO）、evidence、语义模型
- **干什么**：LLM 生成 `Plan`（含 `thoughtProcess` 思路 + `executionPlan` 步骤列表）
- **输出**：`PLANNER_NODE_OUTPUT`（Plan JSON）
- **关键分支**：`IS_ONLY_NL2SQL` 为 true 时走 `Plan.nl2SqlPlan()`，直接构造单步 SQL 计划，**不调 LLM**
- **面试要点**：
  - `Plan` 是**结构化输出**（`@JsonProperty` 注解），LLM 按 schema 生成
  - **计划修复模式**：`PLAN_VALIDATION_ERROR` 非空时，把上一版计划 + 校验反馈一起喂给 LLM，只让它修问题（见 `buildUserPrompt`）

## 8. 计划执行器 PlanExecutorNode（核心分发器）

- **干什么**：三件事——① 校验 Plan 结构 ② 决定下一步走哪个节点 ③ 人工复核分流
- **校验逻辑**（`validateExecutionStep`）：
  - `toolToUse` 必须是 `SQL_GENERATE_NODE / PYTHON_GENERATE_NODE / REPORT_GENERATOR_NODE`
  - SQL 步骤必须有 instruction；Python 步骤必须有 instruction；报告步骤必须有 summary
- **输出**：`PLAN_NEXT_NODE`（下一步节点名）、`PLAN_VALIDATION_STATUS`、`PLAN_VALIDATION_ERROR`
- **关键点**：
  - `currentStep > executionPlan.size()` → 计划完成，去 REPORT_GENERATOR（或 END）
  - 人工复核开启 → 先去 `HUMAN_FEEDBACK_NODE`
- **面试要点**：这是整个 Agent 的**中央调度器**，`PLAN_NEXT_NODE` 驱动条件边路由

## 9. SQL 生成 SqlGenerateNode

- **输入**：当前步骤的 instruction（不是整体 query！）、schema、evidence、dialect
- **干什么**：LLM 生成 SQL，**带完整重试闭环**
- **重试逻辑**（核心，务必讲透）：
  1. 读 `SQL_GENERATE_COUNT`，超过 `max-sql-retry-count`（默认 10）则终止
  2. 读 `SQL_REGENERATE_REASON`（`SqlRetryDto`）：`sqlExecuteFail` / `semanticFail` → 走 `handleRetryGenerateSql`（带失败 SQL + 错误信息重新生成）
  3. 生成后 `SQL_GENERATE_COUNT + 1`
- **防死循环**：`isUnchangedExecutionRetry` —— 若重生成的 SQL 和失败 SQL 一样，直接停止（避免重复执行）
- **历史结果**：`buildPreviousStepResults` 把前面步骤结果拼进提示词（上限 8000 字符）
- **面试要点**：这是「自愈循环」的完整实现，`SqlRetryDto` 是状态传递的关键 DTO

## 10. SQL 执行 SqlExecuteNode（307 行）

- **输入**：`SQL_GENERATE_OUTPUT`、`AGENT_ID`
- **干什么**：
  1. `databaseUtil.getAgentDbConfig(agentId)` 动态取数据源配置
  2. `Accessor.executeSqlAndReturnObject()` 执行 SQL，拿 `ResultSetBO`
  3. **可选**：调 LLM 生成图表配置（`enrichResultSetWithChartConfig`，`enableSqlResultChart` 开关）
- **输出**：`SQL_EXECUTE_NODE_OUTPUT`（分步结果，存 `step_N` 键）、`SQL_RESULT_LIST_MEMORY`、`SQL_REGENERATE_REASON`
- **面试要点**：
  - 「业务逻辑先行，流式输出后置」：先执行 SQL 拿结果，再生成流式展示
  - 结果用 `TextType` 标记符号区分「SQL 文本 / 结果集 JSON / 普通文本」，前端据此渲染

## 11. 语义一致性 SemanticConsistencyNode

- **输入**：SQL、schema、evidence、userQuery、dialect
- **干什么**：**两道校验**——
  1. **结构校验**（`SqlUtil.findGeneratedSqlValidationError`）：确定性规则，检查「单条语句」「无未解析的 ? 占位符」，用 Druid `SQLUtils.parseStatements` 解析
  2. **语义校验**（`nl2SqlService.performSemanticConsistency`）：LLM 判断 SQL 是否符合用户意图，输出 `isPassed` + `reason`
- **输出**：`SEMANTIC_CONSISTENCY_NODE_OUTPUT`（bool），失败时写 `SQL_REGENERATE_REASON`（semanticFail）
- **面试要点**：
  - **结构校验用代码（确定性）+ 语义校验用 LLM（模糊判断）**，两者分工清晰
  - ⚠️ **与我的二次开发的关系**：这个节点已有结构校验，我做的是**更偏「危险操作」的安全拦截**（DROP/无 WHERE 写操作），两者互补——它是「对不对」，我是「危不危险」

## 12. SQL 安全校验 SqlSafetyCheckNode（★ 我二次开发新增）

- **位置**：`SEMANTIC_CONSISTENCY → SQL_EXECUTE` 之间
- **干什么**：纯正则静态校验，拦截 DROP/TRUNCATE/ALTER/GRANT/REVOKE、多语句、无 WHERE 的 DELETE/UPDATE
- **输出**：`SQL_SAFETY_CHECK_NODE_OUTPUT`（bool），失败写 `SQL_REGENERATE_REASON`（semanticFail）
- **面试要点**：
  - 复用既有 `SQL_REGENERATE_REASON` 重试闭环，**零改动接入** SqlGenerateNode
  - 与语义一致性节点的区别：语义校验是「SQL 对不对」，安全校验是「SQL 危不危险」，是独立的纵深防御层

## 13. Python 三兄弟（Generate / Execute / Analyze）

- **PythonGenerateNode**：LLM 生成 Python 分析代码（当 SQL 不够用，需要深度分析时）
- **PythonExecuteNode**：在 Docker 沙盒执行生成的代码
- **PythonAnalyzeNode**：分析执行结果，决定是否需要再来一轮
- **面试要点**：
  - 沙盒位置 `service/code/sandbox/`，容器隔离 + PEP 723 动态依赖 + 资源限制（500MB 内存/1 核/60s 超时）
  - 为什么要有 Python 分支：SQL 能做的有限，复杂统计/绘图需要代码

## 14. 报告生成 ReportGeneratorNode（236 行）

- **干什么**：把前面所有步骤结果汇总，生成 HTML/Markdown 报告（含 ECharts）
- **面试要点**：**多模态输出**——不只是一段文字，而是结构化报告

## 15. 人工反馈 HumanFeedbackNode（85 行，★ 面试高频）

- **输入**：`HUMAN_FEEDBACK_DATA`（反馈内容）、`PLAN_REPAIR_COUNT`
- **逻辑**（三种返回值）：
  - `repairCount >= 3` → `human_next_node = "END"`（超限终止）
  - 无反馈数据 → `"WAIT_FOR_FEEDBACK"`（暂停等用户）
  - 通过 → `PLAN_EXECUTOR_NODE`；拒绝 → `PLANNER_NODE`（`PLAN_REPAIR_COUNT + 1`，保存 `PLAN_VALIDATION_ERROR`）
- **面试要点**：Human-in-the-loop 的实现，靠 Checkpoint 暂停/恢复

---

# 第二部分 · 核心链路深度剖析

## A. 一次完整请求的生命周期（时序）

```
用户提问 "各城市销售额排名"
  → 前端 SSE 连接 GraphController.streamSearch()
  → GraphServiceImpl.graphStreamProcess()
     ├─ 生成 conversationId（多轮） + threadId（本次执行）
     ├─ multiTurnContextManager.buildContext() 拼多轮上下文
     └─ compiledGraph.stream(初始状态, config)  ← 图开始跑
        ├─ 意图识别 → 数据分析类
        ├─ 证据召回 → 业务术语
        ├─ Query增强 → canonicalQuery
        ├─ Schema召回 → 相关表/列
        ├─ 表关系推理 → SchemaDTO（知道表怎么 JOIN）
        ├─ 可行性评估 → 可行
        ├─ Planner → Plan（3 步：SQL→Python→报告）
        ├─ PlanExecutor → 校验通过，PLAN_NEXT_NODE = SQL_GENERATE_NODE
        ├─ SQL生成 → SELECT ...  （SQL_GENERATE_COUNT=1）
        ├─ 语义一致性 → 通过
        ├─ SQL安全校验 → 通过  ★
        ├─ SQL执行 → 结果集（可选生成图表配置）
        ├─ PlanExecutor → 下一步 PYTHON_GENERATE
        ├─ Python生成→执行→分析 → 深度统计结果
        ├─ PlanExecutor → 计划完成 → REPORT_GENERATOR
        └─ 报告生成 → HTML 报告 → END
  → 每个节点输出经 handleNodeOutput() 转 SSE 推给前端
  → 流完成 → handleStreamComplete() → 发 FINAL_ANSWER + COMPLETE 事件
```

## B. 流式输出机制（SSE 是怎么推的）

1. `GraphController` 用 `Sinks.Many<ServerSentEvent>`（unicast + 背压缓冲）做桥梁
2. `compiledGraph.stream()` 返回 `Flux<NodeOutput>`，每个 `NodeOutput` 是某节点的一次输出
3. `NodeOutput` 分两种：
   - 普通状态更新（`FINAL_ANSWER` 之类）
   - `StreamingOutput`（含 `node()` 节点名 + `chunk()` 文本块）—— 这才是要推给前端的流式文本
4. `handleStreamNodeOutput()` 用 `TextType` 标记符号判断文本类型（SQL/JSON/普通），拼成 `GraphNodeResponse` 发 SSE
5. `doOnCancel` 处理客户端断开 → `stopStreamProcessing()` 清理资源

**面试要点**：这是 WebFlux 响应式 + Reactor `Sinks`/`Flux` 的实战，SSE 一推一收，配合 Checkpoint 支持断点续跑。

## C. 多轮对话与状态持久化

- **两个 ID**：`conversationId`（会话级，跨多次提问）+ `threadId`（单次图执行）
- **MultiTurnContextManager**：把历史问答拼进 `MULTI_TURN_CONTEXT`，喂给意图识别和 Planner，实现「记住上文」
- **Checkpoint**：`BaseCheckpointSaver` 抽象，默认 `MysqlSaver`（存 MySQL），保存每次节点执行后的状态
  - 人工反馈恢复：`compiledGraph.updateState()` 写反馈 → `stream(null, resumeConfig)` 从断点继续
  - 客户端断开重连：靠 checkpoint 找回状态

## D. 结构化输出（LLM 怎么返回可靠 JSON）

- 核心是 Spring AI 的 `BeanOutputConverter<Plan>`：根据 DTO 的 `@JsonProperty` + `@JsonPropertyDescription` 生成 JSON Schema，塞进提示词要求 LLM 按 schema 返回
- `LlmService.callUser(user, outputType)` 带 structured-output advisor，返回非法 JSON 时让模型**自我修复**
- 用到的 DTO：`Plan`、`IntentRecognitionOutputDTO`、`SemanticConsistencyOutputDTO`、`QueryEnhanceOutputDTO` 等

**面试要点**：这是「让 LLM 输出结构化数据」的标准解法，比正则解析自由文本可靠得多。

---

# 第三部分 · 面试八股问答（40+ 问）

## 架构与框架

**Q1. 为什么用 WebFlux 而不是 Spring MVC？**
> 核心是流式输出（SSE）：数据分析结果要边生成边推给前端，WebFlux 的响应式模型 + Reactor `Flux`/`Sinks` 天然适合。同步阻塞的 MVC 难以高效支撑长连接流式推送。

**Q2. StateGraph 和普通 if-else 流程有什么区别？**
> 声明式、可路由、可持久化：节点只关心输入输出，路由抽到 EdgeAction；状态统一放 OverAllState；支持 Checkpoint 断点续跑和 PlantUML 可视化。改流程只需改图定义。

**Q3. 怎么保证 LLM 生成的 JSON 可解析？**
> `BeanOutputConverter` 生成 JSON Schema + structured-output advisor，非法时让模型自修复；`PlanExecutorNode` 再做二次结构校验兜底。

**Q4. 状态怎么在多节点间传递？**
> `OverAllState` 共享容器，key 有 KeyStrategy（REPLACE/APPEND），节点 `return Map.of(key, value)` 写回。

## 并发与流式

**Q5. SSE 推送的背压怎么处理？**
> `Sinks.many().unicast().onBackpressureBuffer()`，配合 `tryEmitNext` 检查发送结果，失败说明客户端断开，触发清理。

**Q6. 客户端断开怎么清理资源？**
> `doOnCancel` → `stopStreamProcessing()`：remove StreamContext、释放 Checkpoint、结束 Langfuse span，防内存泄漏。

**Q7. Checkpoint 存哪？怎么恢复？**
> `BaseCheckpointSaver` 抽象，默认 MySQL（MysqlSaver），也可 MemorySaver。恢复时 `updateState` 注入新状态再 `stream(null, resumeConfig)`。

## 设计模式

**Q8. 项目里哪些地方用了设计模式？**
> 数据源层策略模式 + 注册中心（Handler/Registry）；连接器工厂模式 + 模板方法（Accessor/Ddl/Pool 的 Factory + Abstract）；检索融合策略模式（FusionStrategy）；流式输出构建器模式。

**Q9. 新增一种数据库要改多少代码？**
> 加 4 个类（Accessor/Pool/Ddl/Handler）+ 注册枚举，零侵入。因为工厂用 `List<T>` 自动发现 + `EnumMap` 索引。（这是我二次开发验证过的）

**Q10. 工厂模式在这里怎么体现？**
> `DdlFactory` 构造时注入 `List<Ddl>`，按 `getDataSourceType()` 建 `EnumMap`，运行时 `getDdlExecutorByDbType()` 查表。新增 Ddl 实现自动进工厂，符合开闭原则。

## RAG / 检索

**Q11. RAG 在这个项目里增强什么？**
> 增强 NL2SQL 准确率：召回业务术语（证据）、相关表/列（Schema），缩小 LLM 生成 SQL 时的搜索空间。

**Q12. 混合检索是什么？融合排序用什么算法？**
> 关键词（BM25）+ 向量语义，两者结果用 RRF 融合：`score = Σ 1/(k+rank)`，k=60。因为 BM25 分数和余弦相似度尺度不同，RRF 用排名倒数归一化，跨源可加。

**Q13. 为什么不能直接加权 BM25 和向量分数？**
> 两者量纲不同（BM25 无上界，余弦在 [-1,1]），直接加会被大数值主导。RRF 只关心排名，天然规避量纲问题。

## SQL 相关

**Q14. NL2SQL 准确率怎么提升？**
> 四层：Schema 召回（缩小范围）+ 表关系推理（多表 JOIN）+ 证据召回（业务语义）+ 语义一致性校验（纠错回退）。

**Q15. SQL 生成失败的完整重试流程？**
> 执行失败/语义失败 → 写 `SqlRetryDto` 到 `SQL_REGENERATE_REASON` → Dispatcher 路由回 SqlGenerateNode → 带失败 SQL + 错误信息重生成 → `SQL_GENERATE_COUNT` 计数，超 10 次终止，且防「生成相同 SQL」死循环。

**Q16. 语义一致性校验和 SQL 安全校验有什么区别？**
> 语义校验管「对不对」（LLM 判断是否符合意图 + 结构校验），安全校验管「危不危险」（规则拦截危险操作）。两者是独立的纵深防御层。（我的二次开发）

## Python 沙盒

**Q17. 为什么要用 Docker 沙盒执行 Python？**
> LLM 生成的代码不可信，必须隔离执行。容器隔离 + 资源限制（内存/CPU/超时）+ PEP 723 动态依赖 + 失败重试。

**Q18. PEP 723 是什么？**
> Python 脚本内联声明依赖的规范（`# /// pyproject.toml` 块），沙盒据此动态安装依赖，无需预先打包。

## 多模型与可观测

**Q19. 多模型调度怎么实现？**
> 模型注册表（`AiModelRegistry`），运行时按 model_config 表动态切换不同的 LLM/Embedding，兼容 OpenAI 接口规范（Qwen/DeepSeek 等）。

**Q20. 可观测性怎么做？**
> Langfuse 追踪每个节点的 span（token 用量、耗时），OpenTelemetry 埋点。`NodeTracingLifecycleListener` 管理节点级 span 生命周期。

## 你的二次开发（必被追问）

**Q21. 你做了什么二次开发？**
> ① 新增 ClickHouse 数据源（4 个类零侵入，验证开闭原则）；② 新增 SQL 安全校验节点（插入工作流 + 复用重试闭环 + 20 个单测）。

**Q22. ClickHouse 和 MySQL 的元数据有什么不同？**
> ClickHouse 用 `system.databases/tables/columns`，MySQL 用 `information_schema`；ClickHouse 无外键概念，`showForeignKeys` 直接返回空。

**Q23. SQL 安全校验节点为什么不用 LLM 判断？**
> 成本、延迟、确定性：危险 SQL 是确定性规则，用正则/静态分析即可，秒级、零 token、100% 可复现。LLM 判断反而不可靠。后续可用 Druid AST 升级。

**Q24. 你的测试怎么设计的？为什么？**
> 三组 20 个用例：安全 SQL 防误报、危险 SQL 防漏报、边界场景。把校验逻辑抽成纯函数，不依赖容器/DB/LLM，秒级跑完。见测试文档。

---

## 附：关键类速查表

| 类 | 职责 | 一句话 |
|----|------|--------|
| DataAgentConfiguration | 图编排 | 16 节点的 addNode/addEdge |
| GraphServiceImpl | 流式入口 | stream + Checkpoint + SSE |
| PlannerNode / PlanExecutorNode | 计划生成 / 计划分发 | Agent 的大脑和调度器 |
| SqlGenerateNode / SqlExecuteNode | SQL 生成 / 执行 | 带自愈重试闭环 |
| SemanticConsistencyNode | 语义校验 | 结构(代码)+语义(LLM)双校验 |
| SqlSafetyCheckNode ★ | 安全校验 | 我加的，拦截危险 SQL |
| Nl2SqlService | NL2SQL 核心服务 | SQL 生成/校验的 LLM 封装 |
| RrfFusionStrategy | RRF 融合 | 混合检索排序 |
| SaaSandboxPythonCodeExecutorService | Python 沙盒 | 容器隔离执行 |
| DatasourceTypeHandler + Registry | 数据源策略 | 开闭原则典范 |

---

*本手册 v2 覆盖：逐节点精读（15 节点）、核心链路深度剖析（4 大机制）、面试八股问答（24+ 问）。配合项目内其他 4 份文档使用。*
