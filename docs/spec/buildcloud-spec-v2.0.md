# 筑云 · 建筑工程项目管理平台 — 系统边界与实现现状 Spec（v2.0）

| 项 | 内容 |
| --- | --- |
| 版本 | **v2.0（实现现状基线版）** |
| 日期 | 2026-12-05 |
| 性质 | **从「规划计划书」转为「系统边界与实现现状说明书」**。v1.x 描述的是「要做什么」，v2.0 描述「已经是什么、边界在哪、能力有多少」 |
| 状态 | 生效。本文档是**系统边界、技术栈、部署形态的唯一事实来源**；排期仍参考 v1.2（已归档） |
| 与 v1.2 的关系 | v1.2 保留为**历史规划快照**（`docs/archive/buildcloud-spec-v1.2.md`）；v2.0 是其全部已实现部分 + 实现过程中的偏离、新增、裁剪 |
| 代码基线 | `main` @ `0cd7656c`（2026-12-04） |
| 云端版本 | `0cd7656c`（正在运行） |
| 基座 | yudao-cloud（MIT），master-jdk17 分支 |

> 阅读建议：想知道「系统能干什么」看 §2-§4；想知道「用了什么技术」看 §5；想知道「部署在哪、怎么运维」看 §6-§7；想知道「哪些没做、哪些和原计划不一样」看 §8-§9。

---

## 0. 本版最重要的变化（v1.2 → v2.0）

| # | 变化 | 说明 |
| --- | --- | --- |
| C1 | **文档性质变更** | v1.2 是「plan」，v2.0 是「现状 + 边界」。所有章节以**已实现**为准，未实现的进 §9 清单 |
| C2 | **Sentinel 已真实落地** | v1.2 写「基座未内置 Sentinel，W5 按需引入」（D23），v2.0 已引入并使用（ADR-008），网关限流 + 服务熔断均云端生效 |
| C3 | **部署形态变更** | v1.2 规划「本机 16G 开发/压测 + 2C4G 云服务器演示」，实际为 **4C8G 云服务器承载全部 8 服务 + 8 中间件**，本机仅开发 |
| C4 | **压测环境变更** | v1.2 规定「云服务器不产压测数据」（D18），实际**压测已在云端完成**并有实测报告（`docs/testing/resilience-perf-report.md`） |
| C5 | **新增韧性体系** | 四层防护（网关限流 → 接口限流 → 热点限流 → 熔断降级）+ 20 项阈值治理，为 v1.2 未规划的专项 |
| C6 | **服务数确认 8 个** | v1.2 的 D17 收敛结论已落地：4 基座 + 4 自研，与计划一致 |
| C7 | **新增 66 个 ADR 关联决策** | 累计 ADR-001 ~ ADR-008，实现期的关键取舍全部留痕 |

---

## 1. 系统定位与能力边界

### 1.1 一句话定位（现行口径）

面向建筑施工企业的**工程项目管理平台**：Spring Cloud 微服务架构，覆盖项目立项、合同资金、材料库存与集中申领（高并发主战场）、多级审批、异步报表，内置基于 RAG 的企业制度/规范知识库问答，**已部署至云服务器并完成压测验证**。

### 1.2 「是 / 不是」边界表（面试与文档统一口径）

| 是 | 不是 |
| --- | --- |
| 基于开源基座（yudao-cloud）二次开发 | 不是纯自研框架 |
| 六域业务全部自研（project/material/report/ai 模块） | 不重造权限、工作流、文件等通用能力 |
| 高并发申领链路经压测验证（V1/V2 对照） | 不宣称达到生产级 QPS（云端天花板 87-169 QPS） |
| 单租户 + 部门数据权限演示 | 不做多租户商业运营 |
| 云服务器真实部署上线 | 不是容器化 K8s 编排（Java 服务为裸进程 + systemd 风格启动脚本） |
| AI RAG 全链路自研 | 不接真实企业知识库与外部业务系统 |

### 1.3 非目标（明确不做，v1.2 延续）

- 不做支付、商城、会员、公众号、CRM/ERP/WMS 等基座自带业务模块（已裁剪）；
- 不做移动端 / 小程序前端（管理端 Vue3 为唯一前端）；
- 不重造 RBAC / 登录 / 数据权限（直接用基座）；
- 不接真实外部系统（短信、支付沙箱、企业微信等均不接）；
- 不追求生产级安全合规（demo 级，但**公开仓库零密钥泄漏是硬约束**）。

---

## 2. 系统边界（新立）

### 2.1 组织与角色模型

| 维度 | 定义 | 实现状态 |
| --- | --- | --- |
| 租户 | 建筑公司（演示单租户 `zzc`，租户 ID=1） | ✅ 基座多租户能力保留，演示未展开 |
| 部门 | 职能部门与项目部（树形） | ✅ 基座 `system_dept` |
| 角色 | 平台超管、公司管理员、项目经理、材料员、财务、审批人 | ✅ 基座 RBAC + 自定义菜单权限 |
| 数据权限 | 按部门过滤 | ⚠️ **基座能力可用，自研模块尚未全面接入**（见 §9 G-01） |

### 2.2 域边界与用例（六域，全部已实现）

| 域 | 宿主服务 | 已实现用例 | 边界说明 |
| --- | --- | --- | --- |
| **项目域** | `buildcloud-project` | 立项（走审批）、台账、WBS 里程碑、成员、暂停/复工/竣工 | 状态机 `筹备→在建⇄停工→竣工` |
| **合同资金域** | `buildcloud-project`（同服务内分包） | 合同登记、收付款计划、进度款申请（走审批）、变更签证、台账对账 | `com.buildcloud.contract.*` 与 `com.buildcloud.project.*` 分包隔离 |
| **材料域** | `buildcloud-material` | 目录/供应商、入库、**集中申领（高并发）**、申领审批、出库、退料、流水、对账 | **高并发主战场**，V1/V2 双实现可切换 |
| **审批域** | `yudao-module-bpm`（基座） | 三条流程：立项 / 进度款 / 材料申领（含会签、驳回、超时） | 不新增服务，业务流程由本项目配置 |
| **报表域** | `buildcloud-report` | 项目成本、材料消耗、收付款汇总；**异步导出**（分片 + 流式 + 通知） | XXL-Job 分片广播 |
| **AI 域** | `buildcloud-ai` | 文档上传/解析/分块/向量化、RAG 问答（SSE + 引用溯源）、会话记忆 | 自研，非基座 yudao-module-ai |

### 2.3 外部边界（系统与外界的分界）

```
┌────────────────────────── 系统内 ──────────────────────────┐
│  浏览器 → Nginx(80) → Gateway(48080) → 8 个 Java 服务        │
│  中间件：MySQL / Redis / RocketMQ / Nacos / Seata /          │
│          XXL-Job / MinIO / PostgreSQL(pgvector)              │
└────────────────────────────────────────────────────────────┘
          ▲                                          │
          │ 公网(仅 22/80)                            │ 出站
          │                                    ┌─────▼──────┐
     终端用户(浏览器)                          │ LLM API     │
                                               │ (OpenAI 兼容)│
                                               └────────────┘
```

| 边界 | 内容 | 现状 |
| --- | --- | --- |
| **入站** | 仅 22(SSH) / 80(HTTP) 对公网开放；48080~48087 全部被云防火墙拦截 | ✅ 已实现 |
| **出站** | LLM API（OpenAI 兼容协议，主 DeepSeek） | ✅ 已接，Key 走环境变量 |
| **外部依赖** | Maven 仓库（构建期）、GitHub（代码源） | — |
| **不做** | 短信/支付/OAuth2 第三方/企业微信 | 不接 |

### 2.4 访问控制边界（安全口径，如实记录）

| 层 | 机制 | 现状 |
| --- | --- | --- |
| 网络 | 云防火墙 22/80 | ✅ |
| 传输 | **HTTP，无 HTTPS** | ⚠️ 缺口（无域名/证书），见 §9 G-02 |
| 认证 | 基座 JWT（不透明 token + Redis），`@PermitAll` + `@PreAuthorize` | ✅ |
| 注册 | `system.user.register-enabled` 开关，前端无入口 | ⚠️ 后端接口 `@PermitAll` 开放，依赖配置关闭（见 §9 G-03） |
| 演示后门 | `yudao.security.mock-enable`（`test{userId}` 可模拟登录） | ⚠️ 线上为 `true`（见 §9 G-04） |
| 限流 | 网关 + 接口 + 热点 + 熔断四层 | ✅ 已生效，拦截率 95% |

> **这一节是本版最重要的边界声明**：系统在「功能完整」上已达标，在「生产级安全」上明确未达标，二者不可混淆。

---

## 3. 服务职责与实现状态（8 个后端服务）

### 3.1 服务清单

| # | 服务 | 端口 | 来源 | 职责（已实现） | 代码规模 |
| --- | --- | --- | --- | --- | --- |
| 1 | `yudao-gateway` | 48080 | 基座 | 路由 / 鉴权透传 / **Sentinel 限流** | 基座 + 自研 Sentinel 配置 |
| 2 | `yudao-module-system` | 48081 | 基座 | 用户/租户/角色/菜单/字典/站内信/登录 | 基座 |
| 3 | `yudao-module-infra` | 48082 | 基座 | 文件(MinIO)/代码生成/定时任务/配置 | 基座 |
| 4 | `yudao-module-bpm` | 48083 | 基座 | Flowable 8.0.0 工作流引擎 | 基座 |
| 5 | `buildcloud-project` | 48084 | **自研** | 项目域 + 合同资金域 | 117 个 Java 文件 |
| 6 | `buildcloud-material` | 48085 | **自研** | 材料域（高并发主战场） | 135 个 Java 文件 |
| 7 | `buildcloud-report` | 48086 | **自研** | 汇总看板 + 异步导出 | 37 个 Java 文件 |
| 8 | `buildcloud-ai` | 48087 | **自研** | RAG 知识库 + 问答 + Agent | 83 个 Java 文件 |

> 另有 `yudao-server`（单体聚合启动器，模块存在但云端未部署）与 `yudao-module-ai`（基座 AI 模块，保留源码不启用，作设计参考）。

### 3.2 自研服务职责详解

#### 3.2.1 `buildcloud-project`（项目 + 合同，48084）

| 项 | 内容 |
| --- | --- |
| 包结构 | `com.buildcloud.project.*`（项目子域） / `com.buildcloud.contract.*`（合同子域），分包隔离 |
| 对外 API | `/buildcloud-project/project`、`/milestone`、`/member`、`/project/approval`、`/contract`、`/contract/payment-plan`、`/contract/payment-record`、`/contract/change`、`/contract/approval`、`/health` |
| Controller | 10 个 |
| 核心机制 | 立项审批走 Flowable；合同累计收付回写；变更签证关联审批 |
| 依赖 | Seata（跨服务成本归集）、BPM RPC 回调 |

#### 3.2.2 `buildcloud-material`（材料，48085）— 系统技术密度最高

| 项 | 内容 |
| --- | --- |
| 包结构 | `controller(admin/rpc/seata)` / `service(requisition/stock/protection/mq/reconcile/strategy)` / `dal` / `framework(cache/sentinel/job)` / `job` / `enums` |
| 对外 API | `/buildcloud-material/material`、`/category`、`/supplier`、`/stock`、`/stock/reconcile`、`/stock/sharding`、`/requisition`、`/health` |
| Controller | 8 个（含 RPC 与 Seata 专用） |
| **高并发链路** | V1（`SELECT ... FOR UPDATE` 行锁）/ V2（Redis Lua 预扣 + RocketMQ 事务消息）双实现，`RequisitionModeEnum` + `RequisitionSubmitHandlerFactory` 按配置切换 |
| **防护体系** | `HotspotRateLimiter`（Redis+Lua 热点限流）、`MaterialSentinelConfig`（熔断降级）、`TwoLevelCache`（Caffeine+Redis） |
| **一致性** | 对账 Job（D1/D2/D3 三类差异）、Seata AT、幂等消费、延迟关单回滚 |
| **分片** | `bc_stock_log` 4 库 × 8 表 = 32 片，ShardingSphere-JDBC 5.5.3 不接管主数据源（ADR-007） |

#### 3.2.3 `buildcloud-report`（报表，48086）

| 项 | 内容 |
| --- | --- |
| 包结构 | `controller(admin/job|summary)` / `service` / `job` / `dal` / `framework` |
| 对外 API | `/buildcloud-report/summary`（4 个汇总接口）、`/buildcloud-report/job`（导出任务）、`/health` |
| 异步导出 | 建任务 → XXL-Job 分片广播 → 流式写 → MinIO → 站内信通知 |
| 状态机 | WAITING → RUNNING → DONE / FAILED |

#### 3.2.4 `buildcloud-ai`（AI，48087）

| 项 | 内容 |
| --- | --- |
| 包结构 | `service(agent|chat|cost|doc|embedding|eval|memory|prompt|qa|rerank|retrieval|session|tool)` + `framework(chunk|parse|pdf|bm25)` |
| 对外 API | `/buildcloud-ai/doc`、`/qa`、`/health` |
| RAG 链路 | 上传 → Tika 解析 → 滑窗分块 → 千问 embedding → pgvector 入库 → 混合检索（向量 + BM25）→ 重排 → LLM 生成 |
| 特性 | SSE 流式、引用溯源、会话记忆、拒答阈值、Token 限流（RPM/TPM 双限）、Agent 工具调用、评测集 |
| 存储 | MySQL（会话/文档元数据）+ PostgreSQL pgvector（向量） |

---

## 4. 数据边界

### 4.1 数据库分布

| 库 | 用途 | 关键表 |
| --- | --- | --- |
| MySQL `ruoyi-vue-pro`（13306） | 主业务库 + 基座表 | 基座 `system_*`/`infra_*`/`bpm_*` + 自研 `bc_*` |
| MySQL `pm_log_0..3`（同实例多 schema） | 库存流水分片 | `bc_stock_log_0..7` × 4 库 = 32 片 |
| PostgreSQL（5432） | 向量库 | `bc_ai_chunk`、`bc_ai_doc` 向量列 |
| Redis（16379） | 缓存/会话/限流/分布式锁 | 库存预扣、token、限流计数、缓存 |

### 4.2 自研表清单（23 张 + 32 分片）

| 域 | 表 | 数量 |
| --- | --- | --- |
| 项目 | `bc_project`、`bc_project_milestone`、`bc_project_member`、`bc_project_cost` | 4 |
| 合同 | `bc_contract`、`bc_contract_payment_plan`、`bc_contract_payment_record`、`bc_contract_change` | 4 |
| 材料 | `bc_material_category`、`bc_material`、`bc_supplier`、`bc_material_stock`、`bc_requisition`、`bc_requisition_item`、`bc_stock_log`、`bc_reconcile_log` | 8 |
| 报表 | `bc_report_job` | 1 |
| AI | `bc_ai_doc`、`bc_ai_chunk`、`bc_ai_chat_session`、`bc_ai_chat_message`、`bc_ai_memory`、`bc_ai_experiment` | 6 |
| 分布式事务 | `undo_log` | 1 |

**建表规范**：全部 `extends TenantBaseDO`（含 `tenant_id`）；逻辑删除由 ADR-004 统一口径；唯一索引分 A 类（编码/单号，可降级普通索引）/ B 类（结构唯一，保留）。

### 4.3 错误码段位

| 域 | 段位 | 示例 |
| --- | --- | --- |
| project | `1-100-xxx-xxx` | — |
| contract | `1-101-xxx-xxx` | — |
| material | `1-102-xxx-xxx` | `1-102-100-000`（热点限流）、`1-102-130-000`（预扣熔断） |
| report | `1-103-xxx-xxx` | — |
| ai | `1-104-xxx-xxx` | — |

---

## 5. 技术栈全景（含版本，以 `yudao-dependencies` BOM 为准）

### 5.1 语言与框架

| 类别 | 技术 | 版本 | 来源 |
| --- | --- | --- | --- |
| 语言 | Java | **17** | 基座 master-jdk17 |
| 应用框架 | Spring Boot | **3.5.16** | BOM |
| 微服务 | Spring Cloud | **2025.0.3** | BOM |
| 云原生 | Spring Cloud Alibaba | **2025.0.0.0** | BOM |
| 构建 | Maven | 3.6.3（云端） | — |

### 5.2 服务治理

| 类别 | 技术 | 版本 | 用途 |
| --- | --- | --- | --- |
| 注册/配置中心 | Nacos | 3.0.3（容器 `nacos/nacos-server:v3.0.3`） | 服务发现 + 动态配置 |
| 网关 | Spring Cloud Gateway（WebFlux） | 随 Spring Cloud 2025.0.3 | 路由/鉴权/限流 |
| 服务调用 | Spring Cloud OpenFeign | 随 SC | 服务间 RPC（ADR-001） |
| 负载均衡 | Spring Cloud LoadBalancer + 灰度 `grayLb://` | 随 SC | 灰发能力 |
| **限流熔断** | **Sentinel** | **1.8.9**（SCA BOM 托管） | 网关限流 + 服务熔断（ADR-008） |
| 限流（基座） | 基座 `@RateLimiter`（Redisson 令牌桶） | Redisson 4.8.0 | 接口级限流 |
| 分布式锁 | Lock4j + Redisson | 2.2.7 / 4.8.0 | 缓存重建锁等 |

### 5.3 数据与存储

| 类别 | 技术 | 版本 | 用途 |
| --- | --- | --- | --- |
| 主库 | MySQL | 8.4（容器 `mysql:8.4`） | 业务主库 |
| ORM | MyBatis-Plus | 3.5.18.1 | 数据访问 |
| MyBatis | MyBatis | 3.5.19 | 底层 |
| 连接池 | Druid | 1.2.28 | — |
| 动态数据源 | Dynamic Datasource | 4.6.0 | 多数据源 |
| **分库分表** | **ShardingSphere-JDBC** | **5.5.3** | `bc_stock_log` 32 片（ADR-007） |
| SQL 解析 | ANTLR4 Runtime | 4.13.2 | ShardingSphere 依赖仲裁 |
| 向量库 | PostgreSQL + pgvector | `pgvector/pgvector:0.8.7-pg17` | AI 向量存储 |
| 缓存 | Redis | 7.4-alpine | 缓存/会话/限流/预扣 |
| 缓存客户端 | Redisson | 4.8.0 | 分布式能力 |
| 本地缓存 | Caffeine | BOM 托管 | L1 缓存 |
| 布隆过滤 | Redisson BF | 4.8.0 | 防穿透 |

### 5.4 消息与事务

| 类别 | 技术 | 版本 | 用途 |
| --- | --- | --- | --- |
| 消息队列 | **Apache RocketMQ** | 5.3.1（容器 `buildcloud-rocketmq:5.3.1-local`） | 事务消息 + 延迟消息 |
| MQ 客户端 | rocketmq-spring-boot-starter | 2.3.6 | — |
| **分布式事务** | **Apache Seata（AT）** | **2.6.0**（容器 `apache/seata-server:2.5.0.jdk17`） | 跨服务一致性（ADR-006） |

### 5.5 业务组件

| 类别 | 技术 | 版本 | 用途 |
| --- | --- | --- | --- |
| 工作流 | **Flowable** | **8.0.0** | 审批流引擎 |
| 定时任务 | **XXL-Job** | 2.4.0 | 分片广播、对账、导出 |
| 对象存储 | MinIO | `bitnamilegacy/minio:latest` | 文件/导出产物 |
| 文档解析 | Apache Tika | 3.3.1 | PDF/Word 解析 |
| PDF | PDFBox | 3.0.8 | — |
| 中文分词 | Lucene（smartcn） | BOM 托管 | BM25 关键词检索 |
| Excel | 基座 Excel starter（EasyExcel 系） | — | 流式导出 |
| 验证码 | anji-plus-captcha | 2.0.0 | 登录滑块 |

### 5.6 AI 技术栈

| 类别 | 技术 | 版本 | 用途 |
| --- | --- | --- | --- |
| LLM 接入 | OpenAI 兼容协议（主 DeepSeek / 备通义） | — | 对话生成 |
| 向量模型 | 千问 embedding（DashScope） | dashscope-sdk 2.23.6 | 文档向量化 |
| 向量存储 | pgvector | 0.8.7-pg17 | 相似度检索 |
| 检索 | 向量 + BM25 混合 + 重排 | — | RAG 召回 |
| HTTP 客户端 | OkHttp | 5.5.1 | LLM 调用 |
| Spring AI（BOM 备） | spring-ai-alibaba | 1.1.2.2-jdk17 | 未直接使用主链路 |

### 5.7 可观测与运维

| 类别 | 技术 | 版本 | 用途 |
| --- | --- | --- | --- |
| APM | SkyWalking（agent 引入） | 9.7.0 | 链路追踪（云端未起 OAP） |
| 监控 | Spring Boot Admin | 3.5.11 | 服务状态 |
| 指标 | OpenTelemetry | 1.68.0 | — |
| 日志/诊断 | 基座 AccessLog + Arthas（备用） | — | 排查 |
| Sentinel 控制台 | **不部署**（8G 内存约束） | — | 规则走 Nacos |

### 5.8 前端技术栈

| 类别 | 技术 | 版本 | 说明 |
| --- | --- | --- | --- |
| 框架 | Vue 3 + TypeScript | — | 基座 `yudao-ui-admin-vue3` 裁剪 |
| 构建 | Vite | — | `pnpm build:prod` → `dist-prod` |
| UI | Element Plus | — | — |
| 状态 | Pinia | — | — |
| 路由 | Vue Router（history 模式） | — | Nginx fallback |
| HTTP | Axios（拦截器：401 并发刷新队列） | — | — |
| 包管理 | pnpm | 10.34.9（云端） | — |
| Node | Node.js | v24.14.0（云端） | — |

---

## 6. 部署边界（现状，非计划）

### 6.1 部署拓扑

```
                        公网
                          │
                          │ 仅 22 / 80
                          ▼
        ┌─────────────────────────────────────────┐
        │  腾讯云 4C8G / Ubuntu 22.04.5            │
        │  ┌───────────────────────────────────┐   │
        │  │ Nginx :80                          │   │
        │  │  root /home/ubuntu/buildcloud/     │   │
        │  │       frontend-dist                │   │
        │  │  /admin-api/ → 127.0.0.1:48080     │   │
        │  └──────────────┬────────────────────┘   │
        │                 ▼                         │
        │  ┌───────────────────────────────────┐   │
        │  │ 8 个 Java 进程（裸 jar，非容器）     │   │
        │  │  gateway 48080 / system 48081      │   │
        │  │  infra  48082 / bpm    48083       │   │
        │  │  project 48084 / material 48085    │   │
        │  │  report 48086 / ai     48087       │   │
        │  └──────────────┬────────────────────┘   │
        │                 ▼                         │
        │  ┌───────────────────────────────────┐   │
        │  │ 8 个 Docker 容器（全部 127.0.0.1）  │   │
        │  │  mysql 13306 / redis 16379         │   │
        │  │  nacos 8848+9848+8080              │   │
        │  │  rmq namesrv 9876 / broker 10911   │   │
        │  │  seata 8091+7091                   │   │
        │  │  postgres 5432 / minio 9000-9001   │   │
        │  └───────────────────────────────────┘   │
        └─────────────────────────────────────────┘
```

### 6.2 部署规格

| 项 | 值 |
| --- | --- |
| 服务器 | 腾讯云 **4 核 8G** / Ubuntu 22.04.5 LTS |
| 代码路径 | `~/buildcloud`（git 仓库，只拉不推） |
| 前端产物 | `~/buildcloud/frontend-dist`（Nginx root，不入库） |
| 日志 | `~/buildcloud/logs/<service>.out.log` |
| JDK | `/usr/lib/jvm/java-17-openjdk-amd64` |
| 内存约束 | 8 服务分级堆（gateway 256m / system 384m / infra 256m / bpm 320m / project 384m / material 448m / report 256m / ai 512m）≈ 2.8G + 中间件 2.5G |

### 6.3 部署脚本清单（唯一允许的部署入口）

| 脚本 | 用途 | 关键能力 |
| --- | --- | --- |
| `scripts/dev-deploy.sh <服务>` | 后端单服务部署 | 拉码 → 增量编译 → **备份 jar** → 重启 → 探活；`--rollback` 回滚 |
| `scripts/dev-deploy.sh all` | 全量部署 | 改 pom / 加模块时用 |
| `scripts/deploy-frontend.sh` | 前端发布 | 拉码 → 构建 → 自检 → 备份 → 发布 → 4 项回归；`--rollback` |
| `scripts/start-services.sh <服务|all|--stop|--status|--restart>` | 服务启停 | 读 `services.conf` |
| `scripts/check-health.sh [服务]` | 健康检查 | 按响应体 `code` 判定 |
| `scripts/diag-server.sh` | 服务器诊断 | 内存/端口/Docker/JVM/Swap |
| `scripts/services.conf` | **服务清单唯一事实来源** | 名称/端口/堆/探活路径 |

### 6.4 部署纪律（硬约束）

1. **云端只拉不推**：禁止 `git push` / `commit --amend` / 改写历史；
2. **禁止 `scp` 同步源码**：源码走 git，`scp` 仅限产物与日志；
3. **push ≠ 生效**：必须执行部署脚本；
4. **脚本失败即交付失败**：先 `--rollback` 再排查；
5. **一次构建对应一个 commit**：部署输出里的版本号即线上版本。

---

## 7. 高并发与韧性体系（核心专项，v2.0 新增章节）

### 7.1 四层防护

| 层 | 机制 | 阈值 | 生效位置 |
| --- | --- | --- | --- |
| ① 网关限流 | Sentinel `GatewayFlowRule`（IP 维度） | login 10 QPS/IP、business 100 QPS/IP、全局 1000 | `yudao-gateway` |
| ② 接口限流 | 基座 `@RateLimiter` | 写 50/s/用户、读 200/s/用户 | 各 Controller |
| ③ 热点限流 | 自研 Redis+Lua 固定窗口 | 单物料 100/s | `HotspotRateLimiter` |
| ④ 熔断降级 | Sentinel `DegradeRule` | 慢调用>50%@500ms 或 异常>50% → 熔断 10s | `buildcloud-material` |

**判定顺序**：限流在前、熔断在后（限流成本最低，熔断丢弃可服务请求）。

### 7.2 防超卖三道防线

1. **Lua 原子预扣**（`stock-prededuct.lua`）：幂等键 `reqNo`、返回码 1/0/-1/2；
2. **DB CAS 条件更新**：`UPDATE ... WHERE version = ?`；
3. **对账 Job**：D1/D2/D3 三类差异检测与修复。

### 7.3 缓存三层防护

| 问题 | 方案 |
| --- | --- |
| 穿透 | 布隆过滤器（误判率 1%）+ 空值哨兵 60s |
| 击穿 | 逻辑过期 + Redisson 锁重建 + 异步单飞 |
| 雪崩 | TTL 600s ± 60s 随机抖动 |

### 7.4 实测数据（云端，出处 `docs/testing/resilience-perf-report.md`）

| 指标 | 数值 |
| --- | --- |
| 登录链路天花板 | **87 QPS**（P99 4884ms @c300） |
| 库存查询天花板 | **169 QPS**（P99 3673ms @c300） |
| 网关限流拦截率 | **95%**（block 481/507） |
| 业务流量误伤 | 0 |

---

## 8. 与 v1.2 计划的偏离（如实记录）

| # | v1.2 原计划 | v2.0 实际 | 原因 |
| --- | --- | --- | --- |
| D-01 | 本机 16G 开发/压测，云服务器 2C4G 只做演示 | **4C8G 云端承载全部** | 实际资源与压测需求倒逼升级 |
| D-02 | 云服务器不产压测数据（D18） | **压测在云端完成** | 本机压测数字失真（同机抢 CPU），云端更真实 |
| D-03 | Sentinel「按需引入」（D23） | **已引入并使用**（ADR-008） | 专项补齐，spec 原文本就要求 |
| D-04 | V2 目标 QPS ≥ V1×5 | **实测 ×1.18~1.21** | 瓶颈不在扣减方式（QPS 平坦、P50 线性涨），如实记录 |
| D-05 | P99 < 200ms 目标 | **实测 2.4~4.9s** | 同机压测 + 环境限制，非架构问题 |
| D-06 | 报表用 JMeter 压测 | 未单独压测报表 | 时间分配优先级 |
| D-07 | SkyWalking 链路 | agent 引入但 **OAP 未部署** | 8G 内存约束 |
| D-08 | 前端「不深度定制」 | 做了品牌化与登录页重设计 | 演示需要 |

---

## 9. 已知缺口与风险登记（v2.0 诚实清单）

### 9.1 功能/安全缺口

| # | 缺口 | 影响 | 建议 |
| --- | --- | --- | --- |
| G-01 | 部门数据权限未在自研模块全面接入 | 同租户跨部门可见数据 | 补 `@DataPermission` 或 Service 层过滤 |
| G-02 | 无 HTTPS | 明文传输 | 域名 + 证书 + Nginx 443 |
| G-03 | 注册接口 `@PermitAll` 开放 | 后端可被直接注册 | 关闭 `system.user.register-enabled` |
| G-04 | `mock-enable: true` 线上开着 | `test{userId}` 可模拟登录 | 线上置 false |
| G-05 | 演示账号 `admin/admin123` + 前端预填 | 弱口令风险 | 改密码 + 清空 `.env.prod` 预填 |
| G-06 | 熔断云端未复现触发 | 状态机仅有单测覆盖 | 故障注入验证 |
| G-07 | 集群流控未做 | 单实例规则 | 上 Token Server |
| G-08 | `@RateLimiter` 阈值不可热更 | 改需重启 | 自研 SpEL 注解或迁 Sentinel |

### 9.2 技术风险

| # | 风险 | 概率/影响 | 对策 |
| --- | --- | --- | --- |
| R1 | 8G 内存紧（已用 5.8G/7.7G） | 高/高 | 分级堆 + 禁并发起全部服务 + 中间件限额 |
| R2 | 单机单点（无高可用） | 中/高 | 演示级可接受，文档如实说明 |
| R3 | 压测器与服务同机 | 高/中 | 数据标注局限，不外推 |
| R4 | 阿里云镜像缺 Sentinel 坐标 | 中/低 | 走 Maven Central（已记录） |
| R5 | 基座升级成本 | 低/中 | 只读基座，自研隔离 |

---

## 10. 质量与验证现状

| 维度 | 现状 | 数值 |
| --- | --- | --- |
| 单元测试 | 自研模块测试类 | **88 个** |
| 编译 | 全模块 | ✅ 通过（JDK 17） |
| 云端部署 | 8 服务 | ✅ 8/8 健康 |
| 压测 | 登录/库存 | ✅ 有报告（`resilience-perf-report.md`） |
| 文档 | ADR / 计划 / 报告 | ADR-001~008、W0-W8 计划、韧性文档、压测报告 |
| 代码评审 | `code-reviewer` 七维度 | 每个 Phase 执行，Critical 清零 |

---

## 11. 变更记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| v0.9 ~ v1.2 | 2026-11-24 ~ 11-25 | 见归档文档 `docs/archive/` |
| **v2.0** | **2026-12-05** | **性质变更：从规划计划书转为系统边界与实现现状说明书。**新增：§2 系统边界（含访问控制边界与外部边界）、§4 数据边界（23 表 + 32 分片）、§5 技术栈全景（含真实版本）、§6 部署边界（4C8G 现状拓扑与脚本）、§7 高并发韧性体系（四层防护 + 实测数据）、§8 与计划的 8 项偏离、§9 已知缺口 8 项 + 风险 5 项、§10 质量现状；§0 列 7 项核心变化；v1.2 归档 |

---

## 12. 关联文档

| 文档 | 用途 |
| --- | --- |
| [docs/archive/buildcloud-spec-v1.2.md](../archive/buildcloud-spec-v1.2.md) | 历史规划版（排期依据） |
| [docs/ops/resilience-design.md](../ops/resilience-design.md) | 韧性体系详解（可背可展示） |
| [docs/ops/thresholds.md](../ops/thresholds.md) | 20 项阈值清单 |
| [docs/testing/resilience-perf-report.md](../testing/resilience-perf-report.md) | 压测实测数据 |
| [docs/ops/cloud-devops-guide.md](../ops/cloud-devops-guide.md) | 云端运维手册 |
| [docs/decisions/](../decisions/) | ADR-001 ~ ADR-008 |
| [AGENTS.md](../../AGENTS.md) | 协作红线与工程规范 |
| [docs/00-index.md](../00-index.md) | 文档总入口 |
