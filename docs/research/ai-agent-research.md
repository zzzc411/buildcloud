# Agent 化改造研究：结构化数据查询 + Spring AI 评估（ai-agent-research）

| 项 | 内容 |
| --- | --- |
| 版本 | v1.0（2026-12-03） |
| 问题 | ① 让 AI 查结构化数据要不要写工具？② 现在用的是 Spring AI 吗？③ Spring AI 能否自动管上下文/压缩摘要、只需注册工具？ |
| 信息来源 | Spring AI 官方文档（v2.1.0，docs.spring.io）、本地代码核实、LangChain4j 对比资料 |

---

## 1. 先回答三个问题（速览）

| # | 问题 | 答案 |
| --- | --- | --- |
| 1 | 查结构化数据要不要额外写工具？ | **要，而且这是唯一正确的做法**。但"写工具"≠"写 Agent 框架"，给现有 OkHttp 链路加一层 function calling 就够 |
| 2 | 现在用的是 Spring AI 吗？ | **不是**。当前是**手写 OkHttp 直调 OpenAI 兼容协议**，没用任何 AI 框架 |
| 3 | Spring AI 能自动管上下文/压缩摘要、只注册工具吗？ | **部分能**。多轮记忆✅自动、工具循环✅自动；**但"压缩摘要"❌不是自动的**——2.1.0 有 Session Compaction 机制，需要配置，且官方定位是"会话窗口/召回"，不等于自动摘要 |

---

## 2. 现状核实：当前方案**不是 Spring AI**

### 2.1 本地代码证据

```
QwenChatService.java:
  import okhttp3.MediaType / OkHttpClient / Request / RequestBody   ← 手写 HTTP
  调用 OpenAI 兼容协议 /chat/completions

pom.xml 注释（我们自己写的）:
  "① 基座托管的 spring-ai 是 cn.iocoder 二次封装的 preview 版本，行为未验证"
  "为什么用 OkHttp 而不是 RestTemplate"
```

### 2.2 当时的决策与代价

| 决策 | 原因 | 代价（现在显现） |
| --- | --- | --- |
| 手写 OkHttp 直调协议 | 基座的 spring-ai 封装是 preview 未验证；L2-4 依赖污染教训（okhttp 5.5.1 镜像残缺） | **没有工具调用、没有记忆、没有 Agent 循环**——这些要自己从零写 |

**一句话**：当前的 AI 助手是"单轮 RAG 问答机"——检索→拼提示词→调 LLM→返回。它**没有能力**决定"我需要先查数据库"，因为没有把工具定义发给模型。

---

## 3. 查结构化数据的正确姿势：工具调用（Function Calling）

### 3.1 为什么必须用工具，而不是把数据塞提示词

| 方案 | 做法 | 问题 |
| --- | --- | --- |
| ❌ 塞提示词 | 把库存表全量塞进 system prompt | 库表几百行就爆上下文；数据实时变化；token 成本爆炸 |
| ✅ 工具调用 | 把"查询工具"的**描述**发给模型，模型决定何时调用、传什么参数，应用执行后把结果返回 | 按需取数、上下文可控、这是行业标准做法 |

### 3.2 需要写哪些工具（对着你的库表）

| 工具 | 查询目标 | 说明 |
| --- | --- | --- |
| `queryProject` | `bc_project` | 按名称/编号/状态查项目 |
| `queryMaterialStock` | `bc_material_stock` | 查某项目某物料的可用/锁定库存 |
| `queryRequisition` | `bc_requisition` | 查申领单状态（草稿/审批中/已扣减） |
| `queryStockLog` | `bc_stock_log` | 查库存流水（注意：分片表，必须带 projectId） |
| `queryContract` | `bc_contract` | 查合同金额/付款计划 |

**关键设计原则（来自 Spring AI 文档，通用）**：

1. **工具描述就是给模型看的 API 文档**——描述写不清，模型就不知道何时调用；
2. **参数必须带说明**，并且「required 的设置直接影响幻觉」——必填参数模型给不出就会编造；
3. **查询类工具应该是只读的**，并且要**防 SQL 注入**（参数化查询，绝不让模型拼 SQL）；
4. **限制单次返回行数**（如 LIMIT 20），防止结果撑爆上下文。

### 3.3 安全红线（必须做）

| 红线 | 做法 |
| --- | --- |
| **绝不让模型直接写 SQL** | 模型只能选工具+传参数；SQL 由代码模板生成 |
| **租户隔离** | 用 `ToolContext` 传递 tenantId，工具内部强制拼进 WHERE，模型无法绕过 |
| **只读账号** | 给 AI 用的数据库账号只有 SELECT 权限 |
| **行数限制** | 每个工具硬编码 LIMIT |

---

## 4. Spring AI 评估（官方文档 v2.1.0 核实）

### 4.1 现状：已发布 2.1.0（不再是 1.x preview）

官方文档确认的关键能力：

| 能力 | Spring AI 2.x 的实现 | 自动化程度 |
| --- | --- | --- |
| **工具定义** | `@Tool` 注解 + `@ToolParam` 参数描述，或 `FunctionToolCallback` | ✅ 自动生成 JSON Schema 给模型 |
| **工具循环** | `ToolCallingAdvisor` 自动注册进 ChatClient：模型发起调用→执行→结果回传→继续对话，直到无工具调用 | ✅ **全自动**（也支持手动驱动循环） |
| **多轮记忆** | `ChatMemory` + Memory Advisor，按 conversationId 存取 | ✅ 自动加载/保存历史 |
| **会话压缩** | **Session Compaction**（2.x 新增：compaction/recall/system-messages） | ⚠️ 机制存在但**需要配置**，不是"全自动摘要" |
| **MCP** | 客户端/服务端 Boot Starter，支持 STDIO/SSE/HTTP | ✅ |
| **防失控** | `maxCallsPerTool`（默认 40）、`maxTotalToolCalls`（默认 150） | ✅ 内置 |
| **人工确认** | `requiresConfirmation` 暂停工具等待人批准 | ✅ 内置 |
| **可观测** | Micrometer（工具名/耗时/追踪） | ✅ |
| **结构化输出** | 校验 + 自纠正（Schema Validation） | ✅ |

### 4.2 回答"上下文/压缩摘要"的准确答案

**你问的"自动管理上下文、压缩摘要"要拆成三件事**：

| 事项 | Spring AI 是否自动 | 说明 |
| --- | --- | --- |
| **记住对话历史**（多轮） | ✅ 是 | 配 `ChatMemory`（内存/JDBC/Redis 实现）+ `conversationId`，advisor 自动在每次请求前加载、请求后保存 |
| **历史太长怎么办** | ⚠️ 半自动 | 提供**窗口策略**（保留最近 N 条/按 token 预算）；**摘要压缩需要自己配**（Session Compaction 机制提供钩子，摘要把旧历史交给 LLM 总结这件事要你接模型） |
| **工具调用循环** | ✅ 是 | 全自动，含每工具调用上限防失控 |

**准确表述**：「Spring AI 帮你管理**记忆的存取和窗口裁剪**，但**摘要压缩是可选配置**，不是开箱全自动。LangChain4j 的 `MessageWindowChatMemory`/`TokenWindowChatMemory` 也一样——窗口裁剪自动，摘要也要自己接。」

### 4.3 Spring AI vs LangChain4j（2026 现状）

| 维度 | Spring AI 2.x | LangChain4j |
| --- | --- | --- |
| 与 Spring 集成 | **原生**（Boot Starter、自动配置、观察性） | 需手工桥接 |
| 工具定义 | `@Tool` + 自动 Schema | `@Tool` 反射生成 Schema（两者体验接近） |
| Agent 模式 | ChatClient + Advisor 链 | `AiServices` 动态代理 |
| 记忆 | ChatMemory + Advisor | ChatMemory 自动注入 |
| 生态 | Spring 官方维护，版本节奏与 Boot 对齐 | 社区驱动，迭代快 |
| **对本项目的适配** | **基座就是 Spring Cloud 2025 + Boot 3.5**，Spring AI 是天然选择 | 需要引入另一套体系 |

**结论**：如果升级框架，**Spring AI 优先于 LangChain4j**——与基座同源、官方维护、观测性齐全。

---

## 5. 三条路径的取舍（核心决策）

### 路径 A：保持 OkHttp，手写最简 function calling（**推荐先做**）

**工作量**：约 2-3 天

```
现状 QwenChatService（手写 HTTP）
  + ① 请求体加 tools 字段（工具定义 JSON Schema）
  + ② 响应解析 tool_calls
  + ③ 执行工具 → 把结果追加到 messages → 重新请求（循环 2-3 次）
  + ④ 会话历史存 bc_ai_chat_message（表已存在！）
```

| 优点 | 缺点 |
| --- | --- |
| 不引新框架，与现有 127 例测试兼容 | 循环/上限/重试自己写（但就 2-3 个工具，可控） |
| 彻底避开基座 spring-ai preview 的坑 | 没有观测性、没有 MCP |
| **改动面最小，风险最低** | — |

**理由**：qwen-flash 对 OpenAI tools 协议的支持需要实测验证（先跑通 1 个工具再扩展）；手写 2-3 个工具的循环比引入一个新框架的风险低。

### 路径 B：引入 Spring AI 2.x（**第二步做**）

**工作量**：约 1 周

```
+ spring-ai-starter-model-openai（兼容 qwen/dashscope）
+ ChatClient + @Tool 注解写 5 个查询工具
+ ChatMemory（JDBC 存 bc_ai_chat_*）
+ ToolCallingAdvisor 自动循环
```

| 优点 | 缺点 |
| --- | --- |
| 工具循环/记忆/上限全部现成 | **依赖冲突风险**：基座托管的 spring-ai preview 必须先排除（要 ADR + 排查 Boot 3.5 兼容性） |
| 观测性、MCP、结构化输出白送 | 学习成本 |
| 简历价值：Spring AI 是主流方向 | 2.x 很新（文档 2.1.0），生产案例少 |

### 路径 C：直接上 MCP（**过重，不做**）

把数据库查询封装成 MCP Server。适合多客户端消费的场景，单应用内不值。

---

## 6. 推荐实施计划（分两步走）

### 第一步（路径 A，先落地价值）

| # | 任务 | 说明 |
| --- | --- | --- |
| 1 | `QwenChatService` 支持 tools 协议 | 请求加 tools、响应解析 tool_calls |
| 2 | 写 3 个只读查询工具 | `queryProject` / `queryMaterialStock` / `queryRequisition`（JdbcTemplate + 参数化 + LIMIT 20 + 强制 tenant_id） |
| 3 | 会话多轮 | 用已存在的 `bc_ai_chat_session/message` 表存历史 |
| 4 | 前端问答页适配 | 回答里区分「查库结果」与「文档引用」 |

**验收**：问「压测项目还剩多少库存？」→ 模型调用 `queryMaterialStock` → 返回真实数字。

### 第二步（路径 B，框架化）

| # | 任务 |
| --- | --- |
| 1 | ADR：排除基座 spring-ai preview、引入 Spring AI 2.x BOM |
| 2 | 三个手写工具迁移为 `@Tool` 注解 |
| 3 | `ChatMemory` 换 JDBC 实现（复用 bc_ai_chat_* 表） |
| 4 | 配 Session Compaction（长对话摘要） |
| 5 | 手写循环删除，换 `ToolCallingAdvisor` |

---

## 7. 关键风险清单

| 风险 | 缓解 |
| --- | --- |
| **qwen-flash 的 tools 协议兼容性未实测** | 第一步先只加 1 个工具验证，通过再扩展 |
| **基座 spring-ai preview 冲突** | 路径 B 前必须 grep 基座依赖树，记 ADR |
| **模型幻觉参数**（编造 projectId） | 工具内部校验参数存在性，不存在返回友好错误让模型重试 |
| **8G 内存限制** | Spring AI 本身轻量，但注意 ai 服务已有 595MB RSS，加依赖后观察 |
| **SQL 注入** | 模型永远不接触 SQL 文本；参数化查询 |

---

## 8. 版本记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| v1.0 | 2026-12-03 | 首版：现状核实（OkHttp 非 Spring AI）；Spring AI 2.1.0 能力核实（工具循环自动/记忆自动/摘要需配置）；三路径取舍（先手写工具调用再框架化）；推荐实施计划 |
