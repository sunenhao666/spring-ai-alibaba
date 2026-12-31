# DataAgent 完全理解手册

> 目标：读完这份文档，你能**看懂、讲清、答上** DataAgent 的架构与实现。
> 定位：秋招 Java 后端面试的项目深挖指南。所有内容均来自对 `origin/main` 真实源码的阅读。

---

## 0. 一句话概括

**DataAgent 是一个基于 Spring AI Alibaba Graph 的「NL2SQL + 智能数据分析 Agent」**：
用户用自然语言提问，系统通过一个有向状态图（StateGraph）编排的流程，把问题转成 SQL / Python 代码，
执行后生成带 ECharts 图表的 HTML 报告。

它不是简单的 Text-to-SQL 工具，而是**可编排、可扩展、可流式交互、可人工干预**的完整 Agent 系统。

---

## 1. 技术栈全景

| 层 | 技术 | 版本/说明 |
|----|------|----------|
| 语言 | Java | 17+（本项目用 21 也能编译） |
| 框架 | Spring Boot | 3.4.8，WebFlux（响应式） |
| AI 编排 | Spring AI Alibaba | 1.1.2.2，核心是 `StateGraph`（对标 LangGraph） |
| 模型接入 | Spring AI OpenAI 接口 | 兼容 OpenAI 规范的 Qwen/DeepSeek 等 |
| ORM | MyBatis | 3.0.4 |
| 连接池 | Druid | 1.2.22 |
| 向量库 | 可插拔 | simple / Elasticsearch / Milvus |
| Python 执行 | Docker 沙盒 | 容器隔离 + PEP 723 动态依赖 |
| 前端 | Nuxt 3 | 独立工程 |
| 可观测 | Langfuse / OpenTelemetry | 可选 |

---

## 2. 目录结构（后端 `data-agent-management`）

```
src/main/java/com/alibaba/cloud/ai/dataagent/
├── config/          # 核心：DataAgentConfiguration（StateGraph 编排）
├── workflow/
│   ├── node/        # 16 个状态图节点（意图识别、SQL生成、Python分析…）
│   └── dispatcher/  # 条件边路由（EdgeAction）
├── service/
│   ├── graph/       # GraphService：流式入口 + Checkpoint 管理
│   ├── nl2sql/      # NL2SQL 核心服务
│   ├── code/sandbox/# Python Docker 沙盒执行
│   ├── hybrid/      # 混合检索 + 融合排序（RAG）
│   ├── datasource/  # 数据源策略 + 注册中心
│   ├── llm/         # 多模型调度
│   ├── mcp/         # MCP 服务器
│   └── ...          # knowledge/vector/schema/langfuse 等
├── connector/
│   ├── accessor/    # 数据访问抽象（Accessor + Factory）
│   ├── ddl/         # 元数据读取抽象（Ddl + Factory）
│   ├── pool/        # 连接池抽象（DBConnectionPool + Factory）
│   └── impls/       # 各数据库实现（mysql/postgre/clickhouse…）
├── controller/      # REST 入口（GraphController 流式 SSE）
├── entity/mapper/   # MyBatis 持久层
└── enums/constant/  # 枚举与常量（含所有状态 key）
```

关键认知：**`connector` 是"连接什么数据库"，`service/datasource` 是"怎么配数据源"，`workflow` 是"Agent 怎么干活"**，三层职责清晰。

---

## 3. 核心架构：StateGraph 状态图

### 3.1 什么是 StateGraph

`com.alibaba.cloud.ai.graph.StateGraph` 是 Spring AI Alibaba 提供的图编排引擎，思想同 LangGraph：
- 用**节点（Node）+ 边（Edge）**声明式描述工作流
- 节点实现 `NodeAction` 接口：输入 `OverAllState`（全局状态），输出 `Map<String,Object>`（要更新的状态）
- 边分两种：`addEdge`（固定跳转）、`addConditionalEdges`（由 `EdgeAction` 运行时决定跳哪）
- `compile()` 后得到 `CompiledGraph`，可 `invoke`（同步）或 `stream`（流式）

### 3.2 完整流程图（16 节点）

```
START
  → 意图识别 IntentRecognitionNode
      → 证据召回 EvidenceRecallNode
          → Query增强 QueryEnhanceNode
              → Schema召回 SchemaRecallNode
                  → 表关系推理 TableRelationNode
                      → 可行性评估 FeasibilityAssessmentNode
                          ↓
                      规划器 PlannerNode → 计划执行器 PlanExecutorNode
                          │（按计划分发）
                          ├→ SQL生成 SqlGenerateNode → SQL执行 SqlExecuteNode
                          │       ↑（语义失败/安全失败回退）│
                          │       语义一致性 SemanticConsistencyNode ─┘
                          ├→ Python生成 → Python执行 → Python深度分析 ─┘（循环）
                          └→ 报告生成 ReportGeneratorNode → END
      （穿插）人工反馈 HumanFeedbackNode（Human-in-the-loop）
```

### 3.3 状态管理：OverAllState + KeyStrategy

- `OverAllState` 是贯穿全流程的**共享状态容器**，所有节点读写它
- 每个 key 有 `KeyStrategy`（REPLACE 覆盖 / APPEND 追加），在 `DataAgentConfiguration` 的 `keyStrategyFactory` 里注册
- 节点输出通过 `return Map.of(KEY, value)` 写回状态

### 3.4 编排代码位置

`config/DataAgentConfiguration.java` 的 `nl2sqlGraph()` 方法，三件事：
1. 定义 `keyStrategyFactory`
2. `new StateGraph(...).addNode(...).addEdge(...).addConditionalEdges(...)`
3. 用 PlantUML 打印图结构（启动日志里能看到）

---

## 4. 请求如何流进来（入口链路）

1. **HTTP 入口**：`GraphController.streamSearch()`（`GET /api/stream/search`，SSE 协议）
   - 创建 `Sinks.Many`（响应式背压缓冲），返回 `Flux<ServerSentEvent>`
2. **服务层**：`GraphServiceImpl.graphStreamProcess()`
   - 新建或复用 `StreamContext`（每个 threadId 一个）
   - 调 `compiledGraph.stream(初始状态, config)` 得到 `Flux<NodeOutput>`
3. **订阅与推送**：`subscribeToFlux()` 在异步线程订阅，每个节点输出通过 `handleNodeOutput()` 转成 SSE 推给前端
4. **状态保存**：`BaseCheckpointSaver`（默认 MySQL 存 checkpoint），支持断点续跑

**面试重点**：`conversationId`（多轮会话）和 `threadId`（单次图执行）是两个概念，
`MultiTurnContextManager` 管理多轮上下文，这是多轮对话能记住上文的关键。

---

## 5. 逐节点职责速查

| 节点 | 职责 | 关键点 |
|------|------|--------|
| IntentRecognitionNode | 判断用户意图（NL2SQL / 闲聊 / 其他） | 意图分类，决定后续分支 |
| EvidenceRecallNode | RAG 检索业务证据/术语 | 提升 SQL 准确率 |
| QueryEnhanceNode | 改写/规范化用户问题 | 输出 canonical_query |
| SchemaRecallNode | 向量检索相关表/字段 | 缩小 schema 范围 |
| TableRelationNode | 推理表间关系 | 输出 SchemaDTO（多表 JOIN 依据） |
| FeasibilityAssessmentNode | 评估问题能否用数据回答 | 不可行则直接 END |
| PlannerNode | 生成执行计划（Plan） | 拆解成多步骤，LLM 生成 JSON |
| PlanExecutorNode | 校验并分发计划到具体节点 | 计划校验失败回 Planner 修复 |
| SqlGenerateNode | 生成 SQL | 带重试闭环（max-sql-retry-count=10） |
| SqlExecuteNode | 执行 SQL 并返回结果 | 可选调用 LLM 生成图表配置 |
| SemanticConsistencyNode | 校验 SQL 与用户意图一致性 | 不一致回 SQL 生成 |
| PythonGenerate/Execute/Analyze | 生成/执行/分析 Python 代码 | Docker 沙盒隔离执行 |
| ReportGeneratorNode | 汇总成 HTML/Markdown 报告 | 含 ECharts |
| HumanFeedbackNode | 人工审核计划 | Human-in-the-loop，最多修 3 次 |

---

## 6. 三个"面试高光"机制（务必讲透）

### 6.1 Human-in-the-loop（人工反馈）

- 流程跑到 `HumanFeedbackNode` 会**暂停**（Checkpoint 保存，`nextNodeId = HUMAN_FEEDBACK_NODE`）
- 前端提示用户审核计划，用户通过/拒绝后，`GraphServiceImpl.handleHumanFeedback()` 用 `compiledGraph.updateState()` 写入反馈，再 `stream(null, resumeConfig)` **从断点恢复**
- `HumanFeedbackNode`：通过→去执行；拒绝→回 Planner 重新生成，最多修 3 次（`PLAN_REPAIR_COUNT >= 3` 强制 END）

**能讲的点**：Agent 不是全自动的，关键决策留给人，这是企业落地的安全设计。

### 6.2 断点续跑（Checkpoint）

- `BaseCheckpointSaver` 抽象，默认 `MysqlSaver`（存 MySQL），也有 `MemorySaver`
- 每次节点执行后保存 checkpoint，人工反馈恢复、客户端断开重连都靠它
- `releaseCheckpoint()` 在流结束时释放，避免泄漏

### 6.3 SQL 重试闭环（自愈）

`SQL_GENERATE → SQL_EXECUTE → SEMANTIC_CONSISTENCY` 构成闭环，通过 `SQL_REGENERATE_REASON`（`SqlRetryDto`）传递失败原因：
- 执行失败 → `sqlExecuteFail` → 回生成
- 语义不一致 → `semanticFail` → 回生成
- **我二次开发加的安全校验节点也复用了这个机制**（安全失败 → 回生成）

---

## 7. 可扩展性设计（本项目最值钱的部分）

三大工厂全部是**自动发现机制**——Spring 注入 `List<T>`，按枚举自动建 `EnumMap` 索引：

```java
public DdlFactory(List<Ddl> ddls) { /* 遍历注入的 Ddl，按 getDataSourceType() 建索引 */ }
public DBConnectionPoolFactory(List<DBConnectionPool> pools) { /* 按 supportedDataSourceType() 建索引 */ }
public AccessorFactory(List<Accessor> accessors) { /* 同上 */ }
```

**结论**：新增一种数据库 = 加 4 个类（Accessor/Pool/Ddl/Handler）+ 注册枚举，**零侵入**。
这就是「开闭原则」的教科书级落地，也是我两次二次开发的切入点。

---

## 8. RAG 混合检索（加分项）

- `HybridRetrievalStrategy`（接口）+ `AbstractHybridRetrievalStrategy`（模板）：混合检索
- 现有实现 `ElasticsearchHybridRetrievalStrategy`：关键词（BM25）+ 向量语义
- `FusionStrategy`：融合排序，现有 `RrfFusionStrategy` 用 **RRF 算法**：
  `score = Σ 1/(k + rank)`，k=60
  - 为什么用 RRF：不同检索源的分数尺度不同（BM25 分数 vs 余弦相似度），无法直接比较，RRF 用**排名倒数**做归一化，跨源可加

**能讲的点**：这是 RAG 面试高频考点，RRF 原理一句话就能体现深度。

---

## 9. Python 沙盒（安全执行）

- 位置：`service/code/sandbox/`
- `SaaSandboxPythonCodeExecutorService`：在 Docker 容器里执行 LLM 生成的 Python
- 特性：任务级容器隔离、PEP 723 动态依赖（`PythonDependencyMetadataParser`）、
  资源限制（内存 500MB、CPU 1 核、超时 60s）、失败重试（最多 5 次）、自动清理

**能讲的点**：执行不可信代码（LLM 生成）必须隔离，这是安全边界的体现。

---

## 10. 配置与数据模型

### 10.1 关键配置（application.yml）

- `spring.datasource`：**业务数据库**（存 agent、数据源配置、会话等），默认 MySQL，`saa_data_agent` 库
  - 注意：这是存 DataAgent 元数据的库，**不是**被分析的数据源
- `spring.ai.alibaba.data-agent.*`：向量检索 topk/阈值、沙盒参数、SQL 重试次数（10）
- `spring.ai.vectorstore.type: simple`：默认简单向量存储，可切 ES/Milvus

### 10.2 核心表（schema.sql）

| 表 | 用途 |
|----|------|
| agent | 智能体定义 |
| datasource / agent_datasource | 数据源配置及关联 |
| semantic_model / business_knowledge / agent_knowledge | RAG 知识（语义模型/业务知识/智能体知识） |
| logical_relation | 表逻辑关系 |
| chat_session / chat_message | 多轮会话 |
| model_config | 模型配置（多模型调度） |
| user_prompt_config | 提示词配置 |

---

## 11. 面试高频问答（自测清单）

**Q1：这个项目是干嘛的？**
> 自然语言数据分析 Agent：用户问一句话，自动生成 SQL/Python 执行，产出带图表的报告。

**Q2：核心难点是什么？**
> ① NL2SQL 准确率低（用 RAG + Schema 召回 + 语义一致性校验解决）；② 多表复杂查询（表关系推理）；③ 执行 LLM 生成代码的安全（Docker 沙盒 + SQL 安全校验）；④ 多轮对话状态管理（Checkpoint + MultiTurnContext）。

**Q3：StateGraph 和普通流程编排有什么区别？**
> 声明式 + 条件路由 + 状态共享 + 断点续跑。节点只关心输入输出，路由逻辑抽到 EdgeAction，图结构可运行时可视化（PlantUML）。

**Q4：哪里用到了设计模式？**
> 数据源层用**策略模式 + 注册中心**（Handler/Registry），连接器用**工厂模式 + 模板方法**（Accessor/Ddl/Pool 的 Factory + Abstract），检索融合用**策略模式**（FusionStrategy）。

**Q5：你的二次开发做了什么？**
> ① 新增 ClickHouse 数据源（4 个类零侵入）；② 新增 SQL 安全校验节点（插入工作流 + 复用重试闭环 + 20 个单测）。

**Q6：遇到什么坑？**
> ClickHouse 与 MySQL 元数据体系不同（system.* vs information_schema、无外键）；安全校验的正则不如 AST 严谨，可升级 Druid SQL Parser。（详见测试文档"局限"一节）

---

## 12. 建议的阅读顺序（配合面试准备）

1. 先看 `docs/ARCHITECTURE.md`（官方架构图 + 时序图）
2. 读 `DataAgentConfiguration.nl2sqlGraph()`（图结构，本文档 3.4）
3. 读 `GraphServiceImpl`（流式入口 + Checkpoint，本文档 4）
4. 挑 3 个节点精读：PlannerNode（计划）、SqlGenerateNode（重试闭环）、HumanFeedbackNode（人工反馈）
5. 读 connector 三件套 + Factory（理解可扩展性，本文档 7）
6. 读 RrfFusionStrategy（RRF，本文档 8）

---

*本文档与《二次开发与面试准备路线图》《二次开发记录-ClickHouse数据源》《二次开发记录-SQL安全校验节点》《二次开发测试文档-SQL安全校验节点》配套使用。*
