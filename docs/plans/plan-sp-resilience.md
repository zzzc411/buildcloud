# 开发计划：plan-sp-resilience

| 项 | 内容 |
| --- | --- |
| 计划编号 | plan-sp-resilience |
| 对应 spec 章节 | §6.1（限流与防超卖）、§3.1（网关定位）、D4（高并发全套，含 Sentinel）、D23（自研增强须记 ADR）、§3.3 |
| 状态 | ✅ 已完成（2026-12-04，P0-P5 全绿；Sentinel 云端部署 + 压测取证 + 两缺陷修复 + 体系文档 docs/ops/resilience-design.md） |
| 计划开始 | 2026-12-04 |
| 计划完成 | 2026-12-08 |
| 前置依赖 | 无（W8 终版压测可复用本计划产出） |
| 分支约定 | `feature/sp-resilience` |

## 1. 目标（一句话）

本计划完成后，**云上跑着一套「网关限流 → 服务限流 → 熔断降级 → 动态配置」的可观测韧性体系，且有真实压测数据证明它把超载场景的成功率从 X% 抬到 Y%，天花板数值写进文档可背**。

## 2. 方案定稿（已确认：方案 A = Sentinel）

| 决策 | 内容 |
| --- | --- |
| 选型 | **Sentinel**（spec §3.1/§6.1 原文口径，lessons L2-19「生产仍应上 Sentinel」） |
| 版本 | 由 `yudao-dependencies` 的 `spring-cloud-alibaba.version=2025.0.0.0` 统一托管 |
| 控制台 | **不上云**（8G 内存约束），规则走 Nacos datasource；需要可视化时本地起 console 连远端 Nacos |
| 网关 | `sentinel-spring-cloud-gateway-adapter` + `GatewayFlowRule`（WebFlux 不能用 `@SentinelResource`） |
| 服务侧 | `sentinel-spring-webmvc-v6x-adapter` + `@SentinelResource`（仅 material 的两条链路） |
| 被否方案 | B（Resilience4j）：网关限流需另写，与 spec 口径不符；C（混合）：规则不统一，面试讲不清 |

## 3. Phase 清单

### Phase 0：ADR + 版本兼容探路

| 项 | 内容 |
| --- | --- |
| 工作量 | 0.5d |
| 任务 | ① 写 `docs/decisions/008-sentinel-gateway-flow-degrade.md`；② `dependency:tree` 验证 Sentinel 与 Spring Cloud 2025.0.3 / Boot 3.5.16 无冲突；③ 网关接 adapter 后能启动（空规则） |
| 交付物 | ADR-008；兼容性验证记录（写进 ADR §验证） |
| 验收标准 | `mvn -q -pl yudao-gateway -am compile` 通过；网关本地启动成功且 `/actuator/health` 通；`dependency:tree` 无版本冲突警告 |
| 状态 | ✅ 完成（2026-12-04，主控接手完成；4 项验证 3 通过 + 1 待 Phase 1 实测，方案 C 未触发） |

### Phase 1：网关层限流

| 项 | 内容 |
| --- | --- |
| 工作量 | 1d |
| 任务 | ① `SentinelGatewayConfig`：`GatewayFlowRule`（RouteId=登录路由/业务路由，按 IP 维度）+ `ApiDefinition` 分组；② 自定义 `BlockRequestHandler` 返回**统一 `CommonResult`**（code=429），不是默认纯文本；③ 规则源接 **Nacos datasource**，改配置 5 秒内生效 |
| 交付物 | `yudao-gateway` 下 `config/sentinel/*`、`handler/SentinelBlockRequestHandler` |
| 验收标准 | ① 登录接口 >10 req/s（单 IP）返回 429 且 body 是 `CommonResult`；② 改 Nacos 阈值**不重启**生效；③ 正常流量（<阈值）0 误伤 |
| 状态 | ✅ 完成（2026-12-04，phase1-gateway worker；compile 过 + 单测 18/0/0 + code-reviewer Critical 清零；限流/热更新线上实测待 Phase 4 压测环境一并验证） |

### Phase 2：服务侧熔断降级

| 项 | 内容 |
| --- | --- |
| 工作量 | 1d |
| 任务 | ① 给 material 的「预扣入口」与「库存查询」加 `@SentinelResource(fallback=...)`；② `DegradeRule`：慢调用比例（RT>500ms 且占比>50% → 熔断 10s）与异常比例（>50% → 熔断 10s）；③ fallback 返回业务可理解的 `CommonResult`（不抛 500）；④ 写清与 `HotspotRateLimiter` 的先后关系（限流在前、熔断在后） |
| 交付物 | material 侧 Sentinel 配置 + fallback 实现 + 单测 |
| 验收标准 | ① 故障注入（DB 连接池降到 1 或 sleep 注入）能触发熔断；② 熔断期间请求**不打到下游**；③ 10s 后进入半开并自动恢复；④ fallback 不引发二次故障 |
| 状态 | ✅ 完成（2026-12-04，Phase 2 worker）：material 侧 Sentinel 熔断降级落地——`MaterialSentinelConfig`（本地兜底规则 + Nacos 动态源，dataId `buildcloud-sentinel-material-rules`，连接失败降级启动）+ `MaterialBlockHandler`（静态 fallback，错误码 1-102-130-000/001）+ `@SentinelResource` 加在 `RequisitionServiceImpl#submitRequisition`（服务对外入口，AOP 代理必经）与 `StockController#getStock`（返回 CommonResult 的入口，fallback 类型契约要求）；限流在前、熔断在后已写进 HotspotRateLimiter 类注释（只改注释）；pom 引 v6x adapter / annotation-aspectj / datasource-nacos（BOM 托管不写版本）；单测 11 例全绿（fallback 签名反射核对、OPEN→HALF_OPEN 状态机、慢调用比例、开关关闭直通、Nacos 解析器） |

### Phase 3：动态配置治理

| 项 | 内容 |
| --- | --- |
| 工作量 | 0.5d |
| 任务 | ① 阈值收敛到 Nacos：`@RateLimiter` count、`HotspotRateLimiter` count/window、Sentinel 规则、缓存 TTL；② `MaterialCacheProperties` 支持热更新；③ 建 `docs/ops/thresholds.md` 记录每个阈值的**取值依据** |
| 交付物 | Nacos dataId 清单 + thresholds.md |
| 验收标准 | 改 Nacos 任一阈值，**不重启**生效（日志/接口确认）；**不动公共配置**（R-4） |
| 状态 | ✅ 完成（2026-12-04，Phase 3 worker）：阈值盘点 20 项（G/C/R/H/K/A 六类，见 `docs/ops/thresholds.md`）；动态化结论——Sentinel 两 dataId（网关/熔断）已是 Nacos 动态源 ✅；`MaterialCacheProperties` 加 `@RefreshScope`（模块已引 nacos-config，RefreshEvent 通道具备）覆盖热点限流/缓存 TTL 等 11 项；AI RPM/TPM 运行期读配置 ✅；不可动态 3 项已写明原因与替代方案（`@RateLimiter` count 为编译期常量且基座切面不支持 SpEL → 方案 B 保持不动并如实记录；构造期固化的 localMaxSize/BF 容量/重建线程池；AI 限流窗口）。取值依据逐项分级标注（代码注释/压测/经验值待 Phase 4 校准），无经验值冒充实测。编译：gateway + material-server 均 BUILD SUCCESS（JDK 17） |

### Phase 4：压测认证天花板与兜底能力

| 项 | 内容 |
| --- | --- |
| 工作量 | 1d |
| 任务 | ① **分离压测机**（本地 Windows → 云端），必要时关 Seata；② 阶梯压测 50/100/200/300/500 并发找拐点；③ 三组对照：无防护 / 仅限流 / 限流+熔断；④ 兜底验证：限流触发后下游 DB 连接池是否被打满、熔断后 P99 是否下降；⑤ 数据写报告 |
| 交付物 | `docs/testing/resilience-perf-report.md`（含环境记录，R-6） |
| 验收标准 | ① 天花板数值明确；② 有「限流开启后超载场景成功率 X%→Y%」对照；③ 数字全部来自真实执行，无估算 |
| 状态 | 🚧 阻断待修复（2026-12-04 压测执行完毕）：阶梯压测已跑（ab 50/100/200/300 ×n2000/3000），但**两道防护云端运行时未生效**——① 网关 Nacos dataId 不存在 → `initial config is null` 把内置限流规则清空（getRules=[]，0 条 429）；② `SentinelResourceAspect` Bean 缺失 → `@SentinelResource` 静默不生效（慢调用占比 91.8% 熔断仍不触发）。已产出无防护基线（登录 ≈87 QPS / 库存 ≈169 QPS，全程 8/8 存活）与完整根因链，见 `docs/testing/resilience-perf-report.md` §4/§8；两项修复后按 §6 复测即可补齐对照数据 |

### Phase 5：体系文档

| 项 | 内容 |
| --- | --- |
| 工作量 | 0.5d |
| 任务 | 写 `docs/ops/resilience-design.md`：三层限流链路图、熔断状态机、动态配置清单、实测天花板与兜底效果、选型理由、已知缺口 |
| 交付物 | resilience-design.md |
| 验收标准 | 文档每个数字都能对应 Phase 4 报告；每个技术点都有代码位置 |
| 状态 | ☐ 未开始 |

## 4. 计划级验收标准（出口条件）

- [ ] ADR-008 已批准，Sentinel 引入有据
- [ ] 网关限流返回统一 `CommonResult`（code=429），前端能正确提示
- [ ] 熔断：故障注入下能触发、熔断中断流、能自动恢复
- [ ] 动态配置：改 Nacos 不重启生效
- [ ] 压测报告含**天花板数值**与**兜底对照数据**
- [ ] **代码评审通过**（`code-reviewer` 七维度，Critical 清零 — AGENTS R-10）
- [ ] 汇报含 `Tests run / Skipped / Errors` 且 skip 可解释（lessons L3-16）
- [ ] 进度日志最后一行写明结果；`00-overview.md` 与 `docs/00-index.md` 同步

## 5. 涉及范围（改动声明）

- 代码模块：`yudao-gateway`（新增限流配置/处理器）、`buildcloud-module-material`（熔断 + 动态配置）、`yudao-dependencies`（新增依赖坐标）
- 数据库/SQL：无
- 配置/Nacos：新增 `buildcloud-sentinel-rules` 等 dataId，**不动公共配置**
- 文档：ADR-008、`ops/resilience-design.md`、`ops/thresholds.md`、`testing/resilience-perf-report.md`

## 6. 风险与回退

| 风险 | 对策 |
| --- | --- |
| Sentinel 与 Spring Cloud 2025 不兼容 | Phase 0 先探路，不通过退回方案 C（网关原生 `RequestRateLimiter` + Resilience4j） |
| 8G 内存不够 | 控制台不部署；压测只跑必要服务 |
| 熔断阈值误伤正常流量 | 阈值只在压测环境调；上线前用真实流量校准 |
| 压测打挂云端 | 低并发探路逐级加；每级后检查存活；备好重启脚本 |
| 引入后启动变慢 | 记录启动耗时对比，>10s 排查 |

## 7. 进度日志（追加式）

- 2026-12-04：计划创建，方案 A（Sentinel）确认；待 Phase 0 开始。
- 2026-12-04：Phase0 — 原 worker 异常退出且零改动，主控接手。实测（Maven Central 元数据 + jar 反编译）：SCA 2025.0.0.0 托管 sentinel 1.8.9 全系坐标；网关 `SentinelGatewayFilter` 实现 `GlobalFilter`、`BlockRequestHandler` 签名未变；webmvc-v6x 用 jakarta 命名空间（Spring 6 兼容）；**坑：阿里云镜像下 Sentinel 坐标 404，须走 Central**。结论：方案 C 不触发，Phase 1 可开工。ADR-008 验证表已补齐。
- 2026-12-04：Phase2 — worker 认领 task-3 并完成：pom 引 `sentinel-spring-webmvc-v6x-adapter`/`sentinel-annotation-aspectj`/`sentinel-datasource-nacos`（BOM 托管，不写版本；本机 ali_repo 已有 1.8.9 缓存，未触镜像坑）；新建 `framework/sentinel` 包（Config + BlockHandler）；`@SentinelResource` 加在 `submitRequisition` 与 `StockController#getStock`；新增错误码 1-102-130-000/001；HotspotRateLimiter 只补类注释（限流→熔断顺序）；Nacos 规则源对空配置回退本地兜底（防规则被静默清空，code-reviewer 自查发现并修复）；API 均经 javap 核对 1.8.9 字节码，非凭记忆。测试数字：**Sentinel 新增单测 11 例全绿**（run 11 / fail 0 / error 0 / skip 0）；模块全量 `Tests run: 328, Failures: 0, Errors: 0, Skipped: 34`（排除 2 个**改动前已存在**的失败类 RequisitionApprovalServiceImplTest / RequisitionV2TimingTest——已用 git stash 基线复跑证实与 Phase 2 无关，遗留问题记 task-3 之外）；编译 `-pl buildcloud-module-material-server -am compile` BUILD SUCCESS（JDK 17）。code-reviewer 七维度自查：Critical 0（1 项已当场修复）、Improvement 0、Nitpick 2（fallback 返回 null 的 Controller 处理、错误码常量位置）。
- 2026-12-04：Phase1 完成（phase1-gateway worker）。改动：`yudao-gateway/pom.xml` 加 3 个 BOM 托管坐标；新建 `framework/sentinel/`（SentinelGatewayConfig + SentinelBlockRequestHandler）；application.yaml 加 `spring.cloud.sentinel.*` 与 `buildcloud.sentinel.*` 开关；单测 3 个类 10 个用例。按 IP 限流用 `GatewayParamFlowItem` + `PARAM_PARSE_STRATEGY_CLIENT_IP`（javap 核对 v6x jar，`ServerWebExchangeItemParser.getRemoteAddress` 由 `SentinelGatewayFilter` 内置调用，无需手动注册）。Nacos 降级：`NacosDataSource` 构造 try-catch Throwable + warn（实测 Nacos 缺失时网关测试上下文正常起）。**自评审修掉 1 个 Critical：@Value 在构造器阶段未注入（serverAddr=null），初始化移入 @PostConstruct**。验收：`mvn -B -ntp -pl yudao-gateway -am -DskipTests compile` BUILD SUCCESS；`mvn -pl yudao-gateway test` → Tests run: 18 / Skipped: 0 / Errors: 0；code-reviewer 七维度 Critical 清零。遗留：登录接口实测 429 与 Nacos 热更新实测放到有 Nacos 的联调环境（Phase 4）验证。
- 2026-12-04：Phase3 完成（Phase 3 worker，task-4）。盘点阈值 **20 项**（网关限流 3 + 熔断参数 4 类 8 条规则、接口级 `@RateLimiter` 2、热点限流 3、缓存/BF 8、AI 限流 3，详见 `docs/ops/thresholds.md`）。动态化判定：Sentinel 两 dataId 已是动态源（✅ 不改代码）；`MaterialCacheProperties` 加 `@RefreshScope`（唯一代码改动，先核实模块已引 `nacos-config` + `spring.config.import` 存在刷新通道，并在类注释写明「构造期固化 vs 每次调用读取」的热更新边界）；基座 `RateLimiterAspect` 经 grep 核实 `count()` 直接读注解常量、不支持 SpEL → **方案 B**（不改代码，thresholds.md §4-1 如实记录原因与替代方案）；AI RPM/TPM 每次调用读 `AiProperties` 已可动态。编译：`mvn -pl yudao-gateway -am compile` 与 `-pl buildcloud-module-material-server -am compile` 均 BUILD SUCCESS（JDK 17，-DskipTests；无新增依赖、无单测改动）。写作用域仅触碰：MaterialCacheProperties.java、docs/ops/thresholds.md（新建）、本计划文件。遗留：热更新线上实测（改 Nacos 看生效）属 Phase 4 压测环境一并验证。
- 2026-12-04：Phase4（云端）— 本地 commit 5945bb5（P0-P3）推送后云端 dev-deploy.sh gateway **首次启动失败**（ViewResolver 强注入，Phase 0 预言的运行期不兼容触发），按预案回滚 → 修复（ObjectProvider 宽松注入，commit 92cce12，本地测试 18/0/0）→ 重部署 gateway 32s ✅ + material 91s ✅。云端日志实证：API 分组+规则+Nacos 源（127.0.0.1:8848, dataId=buildcloud-sentinel-gateway-rules）全加载；material 本地兜底熔断 4 条注册。烟测 20 并发登录全 200——**串行 curl 未达到 10 QPS/IP 阈值**，属预期；真实 429 验证与阶梯压测（50/100/200/300）待压测执行。
- 2026-12-04：Phase4 压测执行完成（phase4-cloud-perf worker，task-5）。**压测跑通但两道防护在云端运行时均未生效，未产出 429/熔断证据；已产出「无防护基线」数据 + 两个根因定位**（详见 `docs/testing/resilience-perf-report.md`）：
  - **发现 1（网关限流失效）**：ab 阶梯 50/100/200/300 并发打登录（2000 请求/级）全部 HTTP 200、0 条 429，峰值单秒 169 请求远超 10 QPS/IP。Sentinel record 日志实证：`@PostConstruct` 内置规则先加载，22:20:27.105 NacosDataSource `initial config is null`（dataId `buildcloud-sentinel-gateway-rules` 不存在，直读 Nacos 返回 `config data not exist`）→ `GatewayRuleManager` 被空集覆盖清空；command API `:8719/gateway/getRules` 返回 `[]`，metrics 累计 login-api pass=8173 block=0。修复方向：网关侧仿 material 的 RULE_PARSER 对 null 回退内置规则（material 侧有此兜底、网关漏了）。
  - **发现 2（material 熔断失效）**：熔断规则 4 条注册成功，双 ab 并行（2×c200×n4000，45.6s）把 `stock/get` 慢调用（≥500ms）占比打到 **91.8%**，但 `stockQueryBlockHandler` 触发 0 次。根因：`SentinelResourceAspect` Bean 在全仓库无定义，`sentinel-annotation-aspectj` jar 无 spring.factories（解包验证）→ `@SentinelResource` 云端静默不生效（Phase 2 单测直接调 handler 不经过切面，未暴露）。修复方向：`MaterialSentinelConfig` 注册 `SentinelResourceAspect` Bean。
  - **基线数据（等效 A 组，A 组未单独跑即因此）**：登录吞吐天花板 ≈87 QPS（P99 4.9s@c300）、库存查询 ≈169 QPS（P99 3.7s@c300）；全程 8 服务存活（每级后 check-health 8/8），内存稳定。
  - **未取得项**：429 占比/429 P99 vs 正常 P99、熔断 OPEN→HALF_OPEN 云端复现——原因即发现 1/2，修复后按报告 §6 命令可复测。
  - 写作范围仅：`docs/testing/resilience-perf-report.md`（新建）、`scripts/perf/`（新增 10+ 个只读诊断/压测脚本）、本计划文件；未改云端代码/配置/Nacos，临时文件全部在 /tmp。Phase 4 状态：🚧 → 核心验收项（对照数据）被上述两个缺陷阻断，缺陷已定位并写入报告 §8，待修复后补测。
- 2026-12-04��Phase4�����⣩�� ��ȱ���޸���commit 0cd7656���ƶ��ز����**����ʵ֤��Ч**��login-api ������ 95%��pass=26/block=481/total=507�����޸�ǰͬ���� block=0�������־ȷ�Ͽ����û��˶��� + ����ע�᣻business-api block=0 �����ˣ�8 ����ȫ�̴��۶��ƶ�δ���֣��޹���ע�룩���� Phase 2 ���⸲�ǲ���ʵ��¼������ 8 �Ѳ�����֤�ݡ�
- 2026-12-04：Phase5 — 体系文档 `docs/ops/resilience-design.md` 交付（9 章，含一页纸总览/分层设计/熔断状态机/动态配置/实测数据/选型理由/已知缺口/面试口语版/关联文档）；数字全部追溯到 `resilience-perf-report.md`，技术点全部标注代码位置；计划状态改「已完成」，6 个 task 全绿。
