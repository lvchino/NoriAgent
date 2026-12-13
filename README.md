# NoriAgent

> 面向运维场景的智能代理系统：一个入口、三条链路，把「文档问答 / 实时问答 / 告警诊断」分流到最合适的执行方式，并支持把诊断结论沉淀为可复用经验。

基于 **Spring Boot 3.2 + Spring AI Alibaba Graph** 构建，使用阿里云 **DashScope（Qwen）** 作为大模型、**Milvus** 作为向量库。

---

## 🖥️ 界面预览

首页提供三个可点击的示例问题，分别对应文档问答、实时告警问答和告警诊断。下面的告警、日志与诊断截图使用项目内置的 **Mock 数据**演示，不代表已接入生产监控。

![NoriAgent 首页与三个示例入口](docs/screenshots/home.png)

<details>
<summary>展开查看：RAG 文档问答</summary>

运维手册问题走文档检索链路，返回与文档内容对应的处理步骤。

![HighCPUUsage 运维手册问答](docs/screenshots/docs-qa.png)

</details>

<details>
<summary>展开查看：ReAct 实时告警问答</summary>

查询当前活动告警时，Agent 调用告警工具获取演示数据后直接作答。

![当前活动告警问答](docs/screenshots/live-alerts.png)

</details>

<details>
<summary>展开查看：计划驱动的告警诊断</summary>

诊断过程中，前端持续展示规划轮次、工具调用和进度；完成后输出报告。

![告警诊断过程与工具调用进度](docs/screenshots/diagnosis-progress.png)

</details>

<details>
<summary>展开查看：经验确认与已知问题快报</summary>

诊断结束后，候选经验由用户确认沉淀；后续命中已确认经验时，可生成更精炼的已知问题快报。

![候选经验人工确认](docs/screenshots/experience-review.png)

![已知问题快报的部分内容](docs/screenshots/known-issue-report.png)

</details>

---

## 📖 项目定位

NoriAgent 不是一个「什么都能聊」的通用助手，而是针对运维场景做了任务分流的智能代理：

- 用户的一句话进来后，先经过**意图识别**判断属于哪类任务；
- 再路由到**三条独立链路**中最合适的一条执行；
- 诊断类任务结束后，可把根因与处置方案**沉淀为结构化经验**，下次遇到相似告警时被召回，缩短排查路径。

目标是让「查文档、问现状、排告警」这三类高频运维诉求各走其道，而不是全部塞进同一条 ReAct 链路里靠模型自己摸索。

---

## 🔀 三条链路的区别（核心）

入口意图分为 `DOC_QA / LIVE_QA / DIAG_TASK / CLARIFY` 四类，由 [`ChatRouter`](src/main/java/org/example/router/ChatRouter.java) 分流：

| 意图 | 链路 | 适用场景 | 执行方式 |
|------|------|----------|----------|
| **DOC_QA** | RAG 文档问答 | 问运维文档里已有的知识、定义、处置手册 | 向量 + 关键词 BM25 **混合检索**（RRF 融合）后交给模型作答 |
| **LIVE_QA** | ReAct 实时问答 | 问「当前状态」或围绕明确对象的具体问题 | ReAct Agent 自主调用工具（查告警 / 查日志 / 时间等） |
| **DIAG_TASK** | 计划驱动告警诊断 | 交办完整排查任务，要覆盖多目标、出根因+影响+建议+报告 | Planner–Executor–Replanner 多 Agent 编排，带心跳与总时限兜底 |
| **CLARIFY** | 澄清 | 缺少必要对象/目标，无法可靠判断 | 直接返回固定澄清话术，不猜测、不默认全量 |

**降级策略**（均可配置）：意图分类失败 / 超时 / 返回 UNKNOWN / 低置信度时，回退到 `fallback-intent`（默认 `LIVE_QA`）；`DIAG_TASK` 若范围无法抽取，则转 `CLARIFY`。路由分类失败不会阻断请求。

> `/api/ai_ops` 是「一键分析全部当前告警」的独立入口，意图明确，**不经过路由器**，始终走诊断编排。

---

## 🚀 主要功能

- **意图路由**：接入阿里云百炼「决策模型」（System One 兼容协议）做入口意图识别，支持「影子模式」（仅旁路记录不路由）与「正式路由」（三路分流）两种形态。
- **RAG 混合检索**：向量检索 + 关键词 BM25 检索，经 RRF 融合去重；任一路失败可降级为单路，本地关键词索引缺失时可从 Milvus 非破坏性重建。详见 [检索优化报告](docs/rag-retrieval-optimization-report.md)。
- **ReAct 工具调用**：内置时间、内部文档检索、告警查询、日志查询、运维经验检索等工具，由模型自主编排。
- **计划驱动诊断**：`Planner → Executor → Replanner` 多 Agent 协作，`ReplanGuardHook` 限制再规划轮次避免发散，SSE 心跳维持长连接并展示「已执行 Xs」。
- **经验记忆与沉淀**：诊断完成后按报告结构抽取经验草稿，前端弹窗人工核对/编辑后一键确认落库；经验带状态机（CANDIDATE/CONFIRMED/REJECTED/EXPIRED）、Jaccard 去重与敏感信息脱敏，重启可恢复。
- **文档向量化**：上传 `txt/md` 文档自动分片、向量化并写入 Milvus。
- **Web 界面 + RESTful API**：内置测试前端与 SSE 流式接口。

---

## 🧩 架构与核心技术

```
                         ┌─────────────────────────┐
   /api/chat(_stream) ─▶ │  IntentClassifier (百炼)  │  意图识别
                         └───────────┬─────────────┘
                                     │
                         ┌───────────▼─────────────┐
                         │       ChatRouter         │  三路分流 + 降级
                         └───┬───────┬─────────┬────┘
                    DOC_QA   │ LIVE_QA│  DIAG_TASK
                 ┌───────────▼┐ ┌─────▼──────┐ ┌▼───────────────────┐
                 │ RagService │ │ ChatService│ │ AiOpsService       │
                 │ 混合检索    │ │ ReAct Agent│ │ Planner-Executor-  │
                 │ (向量+BM25) │ │ + 工具集   │ │ Replanner 多Agent  │
                 └─────┬──────┘ └─────┬──────┘ └┬───────────────────┘
                       │              │         │  诊断报告
                       ▼              ▼         ▼
                 ┌──────────────────────────────────────┐
                 │ Milvus 向量库 · DashScope(Qwen) · 工具 │
                 └──────────────────────────────────────┘
                                     │  DIAG_TASK 成功
                                     ▼
                 ┌──────────────────────────────────────┐
                 │ DiagnosisExperienceExtractor → 前端确认 │
                 │ → OpsExperienceService (经验记忆)       │
                 └──────────────────────────────────────┘
```

| 技术 | 版本 | 说明 |
|------|------|------|
| Java | 17（编译目标） | 语言与字节码目标 |
| Spring Boot | 3.2.0 | 应用框架 |
| Spring AI Alibaba | 1.1.0.0-RC2 | AI Agent 与多 Agent（Graph）编排 |
| DashScope SDK | 2.17.0 | 阿里云 Qwen 对话 + text-embedding-v4 向量化 |
| Milvus Java SDK | 2.6.10 | 向量数据库客户端 |
| 对话模型 | `qwen-plus` | 稳定别名（快照 `qwen-plus-2025-07-28` 对部分账号返回 404） |
| 意图模型 | `decision-model-preview` | 百炼决策模型，System One 兼容协议，北京节点 |

**代码结构**（`src/main/java/org/example/`）：

```
controller/   ChatController（统一入口）· FileUploadController · OpsExperienceController · MilvusCheckController
router/       ChatRouter（三路分流）· ChatStreamSink / SseChatStreamSink / AccumulatingChatStreamSink · RoutingResult
intent/       IntentClassifier · HttpJevClient(JevClient) · DiagnosisScopeExtractor · ShadowIntentDispatcher · IntentType
service/      RagService · ChatService · AiOpsService · VectorSearchService · OpsExperienceService
              · DiagnosisExperienceExtractor · KeywordIndexService · DocumentChunkService
diagnosis/    DiagnosisContext · ProgressEvent · ReplanGuardHook
agent/tool/   DateTimeTools · InternalDocsTools · QueryMetricsTools · QueryLogsTools · OpsExperienceTools
search/       Bm25Index · RrfFusion · TextTokenizer
config/       DashScope · Milvus · Intent · HybridSearch · OpsExperience · LocalToolConfig 等
```

---

## ✅ 环境要求

- **JDK 17+**（编译目标 17；实测在 JDK 21 下构建稳定。更高版本 JDK 可能触发 Lombok 兼容问题）
- **Maven 3.9+**
- **Docker / Docker Compose**（运行 Milvus 向量库）
- **阿里云 DashScope API Key**（对话与向量化；意图识别复用同一 Key）

---

## ⚙️ 配置方式

所有敏感信息只从环境变量读取，源码与配置中不含真实密钥。

```bash
# 必需：DashScope API Key（对话 / 向量化 / 意图识别共用）
export DASHSCOPE_API_KEY=your-api-key       # Linux/macOS
# PowerShell:  $env:DASHSCOPE_API_KEY="your-api-key"

# 可选：阿里云百炼决策模型业务空间地址（未配置时入口路由自动降级到 LIVE_QA 链路）
export INTENT_CLASSIFIER_BASE_URL=https://ws-your-workspace.cn-beijing.maas.aliyuncs.com
```

关键配置见 [`application.yml`](src/main/resources/application.yml)：

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `server.port` | 9900 | 服务端口 |
| `milvus.host/port` | localhost:19530 | 向量库地址 |
| `spring.ai.dashscope.chat.options.model` | `qwen-plus` | 对话模型 |
| `spring.ai.mcp.client.enabled` | `false` | 关闭 MCP；关闭时由 `LocalToolConfig` 条件装配兜底空 `ToolCallbackProvider`，无需手动指定 profile |
| `rag.hybrid.enabled` | `true` | 混合检索开关，关闭后退回纯向量检索 |
| `prometheus.mock-enabled` | `true` | 告警数据 Mock 开关 |
| `cls.mock-enabled` | `true` | 日志数据 Mock 开关 |
| `ops.experience.store-path` | `./data/ops-experience.json` | 经验持久化文件 |
| `intent.classifier.enabled` | `true` | 意图识别主开关 |
| `intent.classifier.routing-enabled` | `true` | 正式三路分流开关；`false` 时退回原 ReAct 链路 + 影子分类 |
| `intent.classifier.fallback-intent` | `LIVE_QA` | 分类失败/超时/低置信度的降级链路 |

> 若你的 DashScope 账号未开通 `qwen-plus`，把 `spring.ai.dashscope.chat.options.model` 与 `rag.model` 改成已开通的文本模型即可，无需改 Java 代码。

---

## 🚀 启动与测试

### 1. 启动向量库并初始化文档

```bash
# 一键：启动 Milvus → 启动服务 → 上传 aiops-docs 到向量库
make init

# 或手动分步
docker compose -f vector-database.yml up -d
mvn spring-boot:run
make upload          # 上传 aiops-docs/*.md
```

启动后访问 Web 界面：<http://localhost:9900>

### 2. 运行单元测试

```bash
mvn test             # 或 make test
```

单元测试**不依赖 Milvus / DashScope 外部环境**（相关用例走 Mock 或本地临时文件），可直接运行。当前结果：**117 项用例，0 失败 0 错误，6 项跳过**。

被跳过的是**网关式评测/探针类**用例（如 `ExperienceReuseEvalTest`、`BailianSystemOneProbeTest`、`IntentClassificationEvalTest`），它们会发起真实 LLM 调用、消耗额度且依赖外部环境，默认通过 `@EnabledIfSystemProperty` / `assumeTrue` 门控跳过。需要时显式开启，例如：

```bash
# 经验复用对照实验：需 Milvus 运行 + DASHSCOPE_API_KEY，会发起真实诊断调用
mvn test -Dtest=ExperienceReuseEvalTest -Deval.experience=true
```

---

## 💬 示例问题

| 链路 | 示例 |
|------|------|
| DOC_QA | 「文档里 PAY_042 是什么意思？」「数据库连接池耗尽的排查手册怎么写？」 |
| LIVE_QA | 「现在有哪些活动告警？」「检查一下 payment-service 的 CPU 告警原因。」 |
| DIAG_TASK | 「分析当前所有活动告警，逐条排查并生成报告。」「排查 order-service 的内存告警并给出处置建议。」 |
| CLARIFY | 「帮我处理一下那个问题。」（缺少对象，会返回澄清话术） |

命令行示例：

```bash
# 文档上传
curl -X POST http://localhost:9900/api/upload -F "file=@aiops-docs/cpu_high_usage.md"

# 流式对话（SSE，自动路由）
curl -X POST http://localhost:9900/api/chat_stream \
  -H "Content-Type: application/json" \
  -d '{"Id":"demo","Question":"现在有哪些活动告警？"}'

# 健康检查
curl http://localhost:9900/milvus/health
```

---

## 🔌 主要接口

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/chat` | 普通对话（一次性返回，自动路由） |
| POST | `/api/chat_stream` | 流式对话（SSE，自动路由） |
| POST | `/api/ai_ops` | 一键告警分析（SSE，不经过路由） |
| POST | `/api/chat/clear` | 清空会话历史 |
| GET | `/api/chat/session/{id}` | 获取会话信息 |
| POST | `/api/upload` | 上传文档并向量化 |
| GET | `/milvus/health` | Milvus 健康检查 |
| POST | `/api/experience` | 录入候选经验 |
| POST | `/api/experience/confirm-save` | 前端诊断沉淀：一步保存并确认 |
| GET | `/api/experience?status=` | 列出经验（可按状态过滤） |
| POST | `/api/experience/{id}/confirm｜reject｜expire` | 经验状态流转 |
| POST | `/api/experience/search` | 按告警类型/服务/症状检索经验 |

---

## 🧪 Mock 与真实依赖说明

**务必区分口径，避免把 Mock 结果当作真实监控系统的验证：**

- `prometheus.mock-enabled=true`：告警数据来自内置 Mock，**不连接真实 Prometheus**。
- `cls.mock-enabled=true`：日志数据来自 Mock，**不连接真实腾讯云 CLS**。
- MCP 客户端默认关闭（`spring.ai.mcp.client.enabled=false`）。
- **真实依赖**：DashScope（对话/向量化/意图识别）与 Milvus（向量存储/检索）是真实调用，需 API Key 与运行中的 Milvus。

要接入真实监控，需自行实现/替换 `QueryMetricsTools`、`QueryLogsTools` 中的真实数据源分支并关闭对应 Mock 开关。

---

## 📌 当前限制

- **经验短路是「软策略」而非确定性逻辑**：是否跳过文档检索由 prompt 级判断驱动，命中稳定时会明显提速，但对部分服务/场景仍可能继续检索并触发再规划，存在波动，不保证每次都走捷径。
- **真实监控数据源未实现**：CLS 日志的真实分支尚未落地，Prometheus 也以 Mock 为主，接入生产需二次开发。
- **意图低置信度阈值未经大规模评测**：`low-confidence-threshold` 仅为经验值，默认「低置信度即降级」以保安全。
- **经验记忆为单机内存 + 本地文件持久化**：非分布式存储，未做多副本/并发写冲突处理。
- **对照实验数据的口径限制**：仓库中引用的经验复用提速数据来自小样本（3 服务 × 3 次，OFF/ON 各 9 次）真实 LLM 调用的对照实验，且监控数据为 Mock，**仅代表该实验条件下的相对趋势，非生产环境基准**。

---

## 📊 已实现 / 待完善

**已实现**
- ✅ 意图识别 + 三路分流（DOC_QA / LIVE_QA / DIAG_TASK）+ CLARIFY + 降级
- ✅ RAG 混合检索（向量 + BM25 + RRF 融合 + 单路降级 + 索引重建）
- ✅ ReAct 工具调用链路
- ✅ 计划驱动多 Agent 诊断（心跳 / 总时限 / Replan 收敛）
- ✅ 诊断经验抽取 → 前端确认 → 落库 → 召回复用（状态机 / 去重 / 脱敏 / 持久化）
- ✅ 文档上传向量化、Web 界面、SSE 流式输出
- ✅ 单元测试（117 项，不依赖外部环境）

**待完善**
- ⏳ 真实 Prometheus / CLS 数据源接入
- ⏳ 意图置信度阈值与路由效果的规模化评测
- ⏳ 经验存储的分布式/持久化增强
- ⏳ 多租户与权限控制

---

## 📄 许可证

Apache-2.0 License · 详见 [LICENSE](LICENSE)
