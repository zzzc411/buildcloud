# 筑云 · 文档中心索引

> 本文件是 `docs/` 的唯一入口。新文档必须在此登记；未登记的文档视为不存在。

## 目录结构

```
docs/
├── 00-index.md               # 本文件：文档总入口、版本命名规范、登记表
├── spec/                     # 总规格（范围/架构/里程碑的唯一依据）
│   └── buildcloud-spec-v1.2.md
├── plans/                    # 开发计划（从 spec 按周/专项拆分）
│   ├── 00-overview.md        #   计划总览 + 依赖图 + 状态跟踪
│   ├── _template.md          #   计划模板（所有计划从这里复制，含 Phase 结构）
│   ├── _dispatch.md          #   子智能体派发指南（怎么把 Phase 派给 worker）
│   ├── plan-w{1..8}-*.md     #   周计划（W1-W8 已全部拆分）
│   └── plan-sp-*.md          #   专项计划（密钥治理/造数/面试弹药库）
├── decisions/                # ADR 决策记录（spec §11 之后的新决策）
├── architecture/             # 架构图、ER 图、读码笔记、专项设计（W1 起产出）
├── testing/                  # 压测报告、评测集与测试方案
| `ops/resilience-design.md` | 2026-12-04 | 生效 | 高并发韧性体系（四层防护 + 熔断状态机 + 实测天花板 + 面试口语版） |
├── ops/                      # 部署手册、中间件编排、密钥治理、云服务器上线记录
├── interview/                # 面试 Q&A 弹药库（sp-interview-qa，W5 起产出）
└── archive/                  # 历史版本归档（只进不改）
    ├── spec-v0.9-raw.md
    └── buildcloud-spec-v1.0.md
```

## 核心文档（必读顺序）

| 顺序 | 文档 | 说明 |
| --- | --- | --- |
| 1 | [spec v1.2](spec/buildcloud-spec-v1.2.md) | 项目宪法：范围、架构、里程碑、决策记录 D1-D23 |
| 2 | [plans/00-overview.md](plans/00-overview.md) | 计划清单、依赖图与进度 |
| 3 | [plans/_dispatch.md](plans/_dispatch.md) | 子智能体派发指南（含**强制代码评审**步骤） |
| 4 | [plans/_template.md](plans/_template.md) | 开发计划的标准结构（Phase 派发单元） |
| 5 | [ops/lessons-learned.md](ops/lessons-learned.md) | **实战经验与踩坑记录**（46 条，派发上下文包必读） |
| 6 | 根目录 `README.md` | 项目骨架与快速开始 |
| 7 | 根目录 `AGENTS.md` | 人与智能体共同遵守的开发约束（红线 R-1~R-10） |
| 8 | `.agents/skills/code-reviewer/SKILL.md` | **代码评审 skill**（每次写完代码必跑，AGENTS R-10） |

## 版本与命名规范（文档迭代）

**总原则**：仓库内文档分三类，各有不同的迭代方式。

| 类别 | 典型文档 | 迭代方式 | 版本标记 |
| --- | --- | --- | --- |
| **规格类**（沉淀型，改历史即失真） | spec、架构/ER 定稿、压测报告、部署手册 | **升版本 + 归档**：新文件 `xxx-v{major}.{minor}.md`，旧版原样移入 `archive/`，文首版本表 + 文末变更记录留痕 | 文件名内 `v{major}.{minor}` |
| **计划类**（活文档，本来就是工单） | `plan-w*-*.md`、`plan-sp-*.md` | **同文件演进**：状态、任务勾选、进度日志就地更新；仅范围重大变更（如整周砍半）才另立新文件并归档原文件 | 文件头「状态」字段 + 进度日志；**不进文件名** |
| **参考类**（一次性产出或追加型） | 读码笔记、ADR、目录 README | 新建即定稿，小修就地 edit；ADR **只追加不改写**（废弃改状态为「废弃」并注明取代者） | 无版本号 |

细则：

1. **版本号语义**：`major` = 范围/里程碑/架构级变更（须用户确认，记 Dxx/ADR）；`minor` = 描述修正、路径同步、任务细化等不改承诺的变更；
2. **阶段型报告不互相覆盖**：压测报告按阶段命名（如 `perf-report-first-round.md` → `perf-report-final.md`），视为不同文档，不算版本迭代；
3. **归档文件名保持原名**（如 `buildcloud-spec-v1.0.md`）；唯一例外是未按版本命名的 v0.9 原稿（`spec-v0.9-raw.md`）；
4. **禁止**用「最终版/final2/最新/新」等字样命名；**禁止删除**任何已登记文档；被取代走归档；
5. **命名前缀**（全小写 kebab-case）：spec / plan-w{N} / plan-sp / adr-{seq} / perf-report / eval / deploy / reading-notes / design / arch- / middleware-…；日期一律 `YYYY-MM-DD`；
6. **登记即生效**：任何新建/归档/改状态动作，同步更新本文件登记表（一次提交内完成）。

## 文档规则

1. **单一事实来源**：范围/排期/里程碑只看 spec；spec 变更按上表「规格类」方式升版本，禁止原地静默修改；
2. **计划拆分**：进入某周/某专项开发前，计划文件已就位（W1-W8 已拆分，见 `plans/00-overview.md`）；后续新增计划从 `_template.md` 复制；**计划只能细化不扩权**——范围变更必须回 spec（升版本）或记 ADR；
3. **登记制**：新建文档后在本文末尾登记表追加一行（路径、日期、状态）；
4. **归档**：被取代的规格类文档移入 `archive/`，不删除；
5. **语言**：工作文档用中文；对外交付物（README、压测报告）中文为主。

## 文档登记表

| 路径 | 日期 | 状态 | 说明 |
| --- | --- | --- | --- |
| `spec/buildcloud-spec-v1.2.md` | 2026-11-25 | 归档 | 总规格 v1.2（规划版，被 v2.0 取代，归档于 `archive/`） |
| `archive/buildcloud-spec-v1.2.md` | 2026-12-05 | 归档 | spec v1.2 归档副本 |
| `archive/buildcloud-spec-v1.1.md` | 2026-11-24 | 归档 | spec v1.1（被 v1.2 取代） |
| `plans/00-overview.md` | 2026-11-24 | 生效 | 计划总览 + 依赖图（W1-W8 + 3 专项全部拆分） |
| `plans/_template.md` | 2026-11-24 | 生效（v2 结构） | 计划模板（含 Phase 派发单元） |
| `plans/_dispatch.md` | 2026-11-24 | 生效 | 子智能体派发指南与提示词模板 |
| `plans/plan-w0-repo-bootstrap.md` | 2026-11-24 | 已完成 | W0：仓库与文档体系初始化（含工作区迁移同步） |
| `plans/plan-w1-infra-up.md` | 2026-11-24 | 已完成 | W1：环境与基座跑通（P1/P2/P3 全绿，tag `w1`，2026-11-25） |
| `plans/plan-w2-repo-skeleton.md` | 2026-11-24 | 已完成 | W2：基座裁剪 + 4 模块骨架 + 生成器四件套（P1-P4 全绿，tag `w2`） |
| `plans/plan-w3-project-contract.md` | 2026-11-24 | 已完成 | W3：项目域 + 合同域 + 立项/进度款审批（P1-P5 全绿，tag `w3`） |
| `plans/plan-w4-material-v1.md` | 2026-11-24 | 已完成 | W4：材料域 V1 同步链路 + 申领审批闭环（P1-P6 全绿，tag `w4`） |
| `plans/plan-w5-concurrent-v2.md` | 2026-11-24 | 已完成 | W5：高并发改造 V2（P1-P6 全绿） |
| `plans/plan-w6-consistency-report.md` | 2026-11-24 | 进行中 | W6：Seata + 分库分表 + 异步报表 + 压测（P1 ✅） |
| `decisions/006-seata-at-integration.md` | 2026-11-30 | 生效 | ADR-006：引入 Apache Seata 客户端（AT），两自研服务显式声明 starter |
| `architecture/design-seata.md` | 2026-11-30 | 生效 | 分布式事务设计（AT 原理 / AT vs 事务消息 vs 本地消息表 / 线上问题） |
| `architecture/design-ai.md` | 2026-12-01 | 待补 | AI/RAG 设计（向量库选型 / 混合检索 / 拒答阈值 / 成本治理）—— **W7 遗留，W8 补** |
| `plans/plan-w6-consistency-report.md` | 2026-11-24 | 未开始 | W6：Seata + 分库分表 + 异步报表 + 首轮压测 |
| `plans/plan-w7-ai-rag.md` | 2026-11-24 | 已完成 | W7：AI 模块（RAG/混合检索/引用溯源/拒答/Token 治理） |
| `plans/plan-sp-resilience.md` | 2026-12-04 | 进行中 | 专项：高并发韧性体系（Sentinel 网关限流 + 服务熔断降级 + Nacos 动态配置 + 压测取证） |
| `decisions/008-sentinel-gateway-flow-degrade.md` | 2026-12-04 | 生效 | ADR-008：引入 Sentinel（网关限流 + 服务熔断，规则存 Nacos，控制台不上云） |
| `plans/plan-sp-rag-optimization.md` | 2026-12-01 | 未开始 | 专题：RAG 分层优化（索引/查询/召回/重排，7 组量化实验 + RRF vs 加权 + rerank） |
| `plans/plan-w8-final-deploy.md` | 2026-11-24 | 未开始 | W8：终版压测 + 云服务器部署上线 + 收官 |
| `plans/plan-sp-key-management.md` | 2026-11-24 | 进行中 | 专项：密钥与敏感信息治理（P1 模板化/P2 扫描 ✅，随 W2-P2） |
| `plans/plan-sp-demo-seeding.md` | 2026-11-24 | 未开始 | 专项：造数脚本与演示数据 |
| `plans/plan-sp-interview-qa.md` | 2026-11-24 | 进行中 | 专项：面试 Q&A 弹药库（P1 ✅ v0.1；八章待 W5-W7 填充） |
| `decisions/001-rpc-mode.md` | 2026-11-25 | 生效 | ADR-001：服务间 RPC=Spring Cloud OpenFeign（W1-P3 定稿） |
| `architecture/codegen-demo-vue/` | 2026-11-26 | 生效 | 代码生成器 Vue 四件套示例（bc_project，W2-P4 精修产物） |
| `architecture/er-diagram-v0.md` | 2026-11-27 | 生效 | 项目域 + 合同域 ER 图 v0（7 表 66 列，W8 定稿） |
| `decisions/004-unique-index-with-logical-delete.md` | 2026-11-27 | 生效 | ADR-004：逻辑删除与业务唯一约束口径（A 类 Service 校验 / B 类保留索引） |
| `testing/demo-script-w4.md` | 2026-11-28 | 生效 | W4 端到端演示走查手册（申领→会签→出库→退料→对账，含 curl 与对账 SQL；**非性能报告**） |
| `testing/smoke-w5.md` | 2026-11-29 | 生效 | **W5 高并发冒烟报告**（三断言全过；V2 吞吐数据缺，移交 W6 正式压测） |
| `testing/eval-qa-set.md` | 2026-12-01 | 生效 | **W7 RAG 评测报告**（20 题 100%，拒答 5/5；含 mock vs 真实模型对比与判分 bug 复盘） |
| `testing/frontend-integration-audit-2026-12-02.md` | 2026-12-02 | 生效 | **前后端联调审查报告**（自研前端页面 0 个、菜单组件缺文件、W2 四件套 Vue 未落地、前端 src 817 文件未入库） |
| `decisions/003-bpm-callback-forwarder.md` | 2026-11-27 | 生效 | ADR-003：BPM 审批结果跨服务回调转发器（push，含 pull 降级预案） |
| `decisions/002-nacos-namespace.md` | 2026-11-25 | 生效 | ADR-002：本地 Nacos 命名空间改用 public（临时，W2 再评估） |
| `architecture/arch-overview-v0.md` | 2026-11-25 | 生效 | 架构图 v0（读码定稿版，含与 spec §3.1 差异标注） |
| `architecture/reading-notes-gateway.md` | 2026-11-25 | 生效 | 网关鉴权链路读码笔记 |
| `architecture/reading-notes-rpc.md` | 2026-11-25 | 生效 | 服务间 RPC 读码笔记 |
| `architecture/reading-notes-bpm-integration.md` | 2026-11-25 | 生效 | BPM 集成模式读码笔记（W3/W4 复刻清单） |
| `architecture/reading-notes-starter.md` | 2026-11-25 | 生效 | starter 体系读码笔记（自研引用建议） |
| `ops/deploy-local.md` | 2026-11-25 | 生效 | 本地部署手册 v1（中间件编排 + 服务启动章节） |
| `ops/middleware-limits.md` | 2026-11-25 | 生效 | 中间件内存限额表与分批启动建议 |
| `ops/lessons-learned.md` | 2026-11-26 | 生效（v1.0，追加式） | **实战经验与踩坑记录**（环境/基座/流程三类，W0-W2 沉淀；派发上下文包必读） |
| `interview/qa-bank.md` | 2026-11-25 | 生效 | 面试弹药库 v0.1（九章框架 + 二次开发叙事章） |
| `decisions/000-template.md` | 2026-11-24 | 生效 | ADR 模板 |
| `architecture/design-seata.md` | 2026-11-30 | 生效 | **Seata AT 跨服务设计**（场景与时序 / AT 原理 / AT vs 事务消息 vs 本地消息表 / 全局锁 / 线上排障；W6-P1） |
| `architecture/design-async-report.md` | 2026-11-30 | 生效 | **异步报表设计**（为什么不能同步导出 / 分片广播+流式写+对象存储+通知 / EasyExcel(Fesod) 与 POI 内存对比 / 失败重试与分片断点 / 线上问题与已知限制；W6-P3） |
| `architecture/design-sharding.md` | 2026-11-30 | 生效 | **分库分表设计**（bc_stock_log 32 片 / 分片键为什么选 project_id / 32 片怎么算 / 跨片查询为什么拒绝而非聚合 / 迁移四步+回滚预案 / 扩容取模 vs 一致性哈希 / 为什么没让 ShardingSphere 接管主数据源；W6-P2） |
| `decisions/006-seata-at-integration.md` | 2026-11-30 | 生效 | ADR-006：引入 Apache Seata 客户端（AT，2.6.0），两自研服务显式声明 starter |
| `decisions/007-shardingsphere-jdbc-stock-log.md` | 2026-11-30 | 生效 | ADR-007：引入 ShardingSphere-JDBC 5.5.3 但**不接管主数据源**；ANTLR 运行时仲裁 4.13.2 |
| `archive/spec-v0.9-raw.md` | 2026-11-24 | 归档 | spec v0.9 原稿 |
| `archive/buildcloud-spec-v1.0.md` | 2026-11-24 | 归档 | spec v1.0（被 v1.1 取代） |
| [jvm-memory-perf-analysis.md](ops/jvm-memory-perf-analysis.md) | JVM 内存分配与性能瓶颈分析（4档方案/压测极限/限流器发现/堆外拆解 v1.2） |
| [ai-agent-research.md](research/ai-agent-research.md) | Agent 化研究：结构化数据工具调用 + Spring AI 2.1 评估 |
| [plan-w8-p12-ai-agent-loop.md](plans/plan-w8-p12-ai-agent-loop.md) | AI 助手 Agent 化改造（单智能体循环+记忆+摘要+兜底） |
| [agent-baseline-eval.md](testing/agent-baseline-eval.md) | Agent 基线评测报告（12例四层，75%→91.67%） |`n| [resume-bullets.md](interview/resume-bullets.md) | 简历项目描述（A/B/C 三版 + 数字口径自查表 + 追问清单） |
