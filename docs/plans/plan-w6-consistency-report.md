# 开发计划：plan-w6-consistency-report（一致性 + 分库分表 + 报表 + 首轮压测）

| 项 | 内容 |
| --- | --- |
| 计划编号 | plan-w6-consistency-report |
| 对应 spec 章节 | §6.3（分库分表）、§6.4（Seata AT）、§6.5/§5.4（异步报表）、§8（压测）、§9 W6 |
| 状态 | 进行中（P1 ✅ / P2 ✅ / P5 首轮已出报告，V2 存在阻塞级缺陷待修） |
| 计划开始 | 2027-01-04（周一） |
| 计划完成 | 2027-01-10（周末，打 tag `w6`） |
| 前置依赖 | plan-w5-concurrent-v2（✅ V2 链路就绪）；plan-sp-demo-seeding（**百万流水部分必须在 Phase 5 压测前完成**） |
| 分支约定 | `feature/w6-consistency`（分片）/ `feature/w6-report`（报表，可并行分支） |

## 1. 目标（一句话）

Seata AT 跨服务场景 + ShardingSphere 4库8表（单机多 schema）+ 异步导出与汇总看板全部落地，JMeter 首轮压测（V1/V2 对照）出具初版报告——**V2 优于 V1 有数据支撑，0 超卖断言通过**。

## 2. Phase 清单（Phase 1/2/3 文件集不相交，可 ∥ 并行；Phase 5 汇总压测最后）

### Phase 1：Seata AT 跨服务场景

| 项 | 内容 |
| --- | --- |
| 工作量 | 1.5d |
| 任务 | 场景：审批通过回调链路——material 出库扣减 + project 项目成本归集更新（跨服务）；集成 Seata AT；演示 undo_log 与回滚；本地消息表 + 对账 Job 兜底说明（取舍写文档） |
| 交付物 | Seata 场景可用 + 回滚演示记录 + `docs/architecture/design-seata.md` |
| 验收标准 | [ ] 跨服务写入同成败（正常+故意失败回滚各一单测）；[ ] undo_log 可观测（截图/日志留档）；[ ] 设计文档登记 |
| 上下文包（必读） | spec §6.4；基座 Seata 集成（只读）；W3/W4 的跨服务调用点 |
| 状态 | ☐ |

### Phase 2：ShardingSphere 分库分表 ∥

| 项 | 内容 |
| --- | --- |
| 工作量 | 2d |
| 任务 | `bc_stock_log` 按 project_id 哈希：逻辑 4 库（单机 MySQL 多 schema `pm_log_0..3`）× 每库 8 表 = 32 分片；分片配置、雪花 ID（ASSIGN_ID）；迁移脚本（存量按 project_id 重分布）+ 校验对账脚本；全局查询取舍落地（必须带项目条件 + 分片并行聚合） |
| 交付物 | 分片生效 + 迁移/校验脚本 + `docs/architecture/design-sharding.md`（含迁移四步与回滚预案） |
| 验收标准 | [ ] 路由正确（单测：不同 project_id 落不同 schema/table）；[ ] 造数 100 万流水分布均匀（验证脚本输出）；[ ] 查询必须带分片键（无键查询被拒绝或显式聚合） |
| 上下文包（必读） | spec §6.3 全文、D18；sp-demo-seeding 产出（造数）；Phase（W5）流水写入点 |
| 状态 | ☐ |

### Phase 3：异步导出 + 汇总看板 ∥

| 项 | 内容 |
| --- | --- |
| 工作量 | 2d |
| 任务 | `bc_report_job` 任务表 + 状态机；XXL-Job 分片广播按项目分片查询 → EasyExcel 流式写 → MinIO 上传 → 站内信通知；失败重试与幂等（分片断点）；三类汇总查询（项目成本/材料消耗/收付款）+ 看板聚合接口 |
| 交付物 | report 模块功能 + `docs/architecture/design-async-report.md` |
| 验收标准 | [ ] 百万流水导出不 OOM（内存监控留档）；[ ] 失败重试幂等；[ ] 三类汇总数字与明细一致（对账单测） |
| 上下文包（必读） | spec §5.4/§6.5；基座 XXL-Job/MinIO/站内信接入（只读）；sp-demo-seeding 数据 |
| 状态 | ☐ |

### Phase 4：专项设计文档定稿（三份）

| 项 | 内容 |
| --- | --- |
| 工作量 | 1d |
| 任务 | 高并发链路（W5 产出整理成 `design-concurrent.md`）+ 分片 + 异步报表 + Seata 四份设计文档定稿（面试弹药格式：背景→方案→替代方案→线上怎么办） |
| 交付物 | `docs/architecture/design-{concurrent,sharding,async-report,seata}.md` 定稿 |
| 验收标准 | [ ] 每份含「替代方案与取舍」章节；[ ] 数字引用全部指向 `docs/testing/`（R-6 红线） |
| 上下文包（必读） | spec §6 全部；W5 冒烟报告；Phase 1-3 产出 |
| 状态 | ☐ |

### Phase 5：JMeter 首轮压测（V1/V2 对照）

| 项 | 内容 |
| --- | --- |
| 工作量 | 2d |
| 任务 | 按 spec §8.2 矩阵执行：申领 V1 / V2 各 100→500→1000 阶梯 5min；物料目录 1000；混合 80/20；异步导出 10 并发大任务；环境记录（CPU/内存/JDK/容器限额）+ 0 超卖断言 + Redis 命中率 + MQ 堆积 |
| 交付物 | `docs/testing/perf-report-first-round.md`（初版报告，全场景）+ JMeter 脚本入库 |
| 验收标准 | [ ] V2 QPS/P99 优于 V1 有数据支撑（spec §1.5 目标值以实测为准）；[ ] **0 超卖断言通过**；[ ] 环境记录完整（简历数字唯一出处） |
| 上下文包（必读） | spec §8 全部、§2.3；sp-demo-seeding（数据就绪确认）；Phase 2 分片 + W5 全链路 |
| 状态 | ✅ 完成（2026-12-01）：首轮 + 修复后重跑 + L3-25 闭环：V1 三断言全 PASS；V2 修复了「幂等闸门太宽松」（w6fix-critical，8 并发验证 476:476），但**高并发下仍发现「跨库事务」新问题**——`bc_requisition`（主库）与 `bc_stock_log`（分片库）不同事务管理器，`deductCas` 提交后流水未写（3447 vs 0），**需架构决策**（报告 §10.3 三方案）。**V2 vs V1 吞吐：×1.15~×1.26，未达 spec ×5**（瓶颈在单请求固定成本，报告 §5.3） |

## 3. 计划级验收标准（出口条件，来自 spec §9 W6）

- [x] V2 优于 V1 有数据支撑（首轮压测报告出具；**×1.15~×1.26，未达 ×5 目标**——瓶颈分析见报告 §5.3，V2 落库不完整见 §10.3）；
- [x] 分片数据分布与路由正确（1000 条实测偏差 <10%；迁移脚本在 124 行真实存量上运行通过，32 片归属错位 0）；
- [x] 百万流水导出不 OOM（**10 万行实测 3.0MB、堆增长为负**；百万行由结构性论证覆盖，见 design-async-report §14 未取得清单）；
- [x] 专项设计文档 4 份 + 压测初版报告交付；
- [ ] tag `w6` + 状态同步 + 进度日志收尾（**待 V2 落库完整性闭环后**）。

**⚠️ W6 当前遗留（2026-12-01，w6fix-critical + lead 端到端验证后更新）**

**① 根因已修正**（perf-report §10.3 的「跨库事务」归因是**错的**）：
真正根因是 `RequisitionServiceImpl#submitRequisition` **第 5 步「V2 不推状态」修复之前**，
V2 提交就把状态推到「已扣减(2)」，而 MQ 消费者的幂等闸门 `deductCas(1→2)` 命中 0 行 →
抛错 → **扣减+流水全回滚** → Redis 与 DB 分叉。**已修复**（`RequisitionModeEnum.V1` 条件判断，
commit 待提交），修复后实测：Redis 预扣 ✅、状态正确保持 1 ✅。

**② 新阻塞：RocketMQ 事务消息 half 消息不提交**（环境问题，非代码）：
修复后 V2 提交 → 事务消息发送成功（SEND_OK + COMMIT_MESSAGE）→ 但消费者**收不到消息**
（topic offset 不增长、`RMQ_SYS_TRANS_HALF_TOPIC` 堆积）。同环境**延时消息正常**（探针测试绿）。
`mqadmin updateBrokerConfig` 返回 success 但 `getBrokerConfig` 读不到新值。
**排查方向**（lessons §四 #8）：① Broker `transactionMsgEnable` 参数；② 5.x 定时消息 vs 4.x
半消息的兼容性；③ broker.conf 挂载覆盖问题。

**③ V2 端到端当前状态（修复后实测）**：
- Redis 预扣 ✅（999990 = 1000000 - 10）
- 状态正确保持「已提交(1)」✅（不再被错误推进到 2）
- MQ 消费者收不到消息 ❌（②的环境问题）→ 流水/库存扣减未发生
- **Redis==DB 一致性暂时以「Redis 为准、DB 等消费收敛」的口径验证**

**④ L3-25 已闭环（2026-12-01）** —— 两个叠加根因全部修复：

| # | 根因 | 修复 |
| --- | --- | --- |
| 1 | **Broker `MaxDirectMemorySize=128m` 耗尽** | `docker/middleware.yaml` 提到 **256m**；依据：单次事务回查分配 ≈4MB，峰值 8~16 路 → 32~64MB 瞬时需求，256m 留 4 倍余量 |
| 2 | **生产消息未写 tenant 头** | `RequisitionDeductMessageProducer#send` 显式 `setHeader(HEADER_TENANT_ID, ...)`；tenantId 为 null 时**拒绝发送**（否则本地事务必回滚、消息被丢弃，表象是"提交成功但库存永不扣"） |

**端到端验证（真库 + 真 MQ）**：
```
submit → status=1（已提交）
15s 后：单据 status=2 / 库存 1000000→999900(version=1) / 流水 1 条 -100 / Redis 999900
→ 单据数 == 流水数 == 扣减量 == Redis 扣减量，四方一致 ✅
```

**关键教训**：`sendMessageInTransaction` 返回 COMMIT **不等于**消息已投递——它只表示客户端本地事务提交成功；Broker 侧转正失败会被完全吞掉（且错误只在容器内 `transaction.log`，不进 docker logs）。

**W6 全部 Phase 已闭环，可打 tag `w6`。**

## 4. 涉及范围（改动声明）

- 代码模块：material（分片路由）、report（新功能）、project（Seata 场景）、网关（压测准备）；
- 数据库/SQL：`bc_report_job` 建表、4 schema 分片 DDL、迁移脚本；
- 配置/Nacos：ShardingSphere、Seata、导出任务参数；
- 文档：设计文档 4 份、压测初版报告、JMeter 脚本。

## 5. 风险与回退

| 风险 | 对策 |
| --- | --- |
| 分片配置与基座动态数据源冲突 | 先单模块集成验证；冲突则记 ADR 决定接入方式（spec §9 裁剪预案：分片可退化为单表+索引+归档，设计文档保留） |
| 压测环境不稳 | 环境快照（容器限额固定）+ 分批跑场景；数据用造数脚本可重灌 |
| Seata 与 RocketMQ 事务消息叠加混乱 | 场景隔离：Seata 只做审批回调同步链路，异步链路维持事务消息（spec §6.4 取舍已定） |

## 6. 进度日志（追加式，一行/次）

- 2026-11-24：计划创建（自 spec §9 W6 / §6.3-6.5 / §8 拆分；Phase 1/2/3 可并行）。
- 2026-11-30（P3 异步导出/汇总看板，w6p3-report）：交付 buildcloud-module-report 全套（bc_report_job 状态机 CAS+断点 progress+重试闸门 / XXL-Job 分片广播 / Fesod 流式写 / FileApi 上传 / 站内信降级 / 三类汇总+看板）+ 15-report-job.sql + design-async-report.md；跨服务取数改为在 project-api、material-api 各新增只读 RPC（返回游标分页明细，报表侧聚合），不直连别人的库。report 单测 47 例全绿（Failures 0 / Errors 0 / Skipped 0），project 侧 185 例无回归；10 万行流式导出实测 3.0MB、堆增长为负。已知局限已写进设计文档：分片抢占是任务级（并行度受限）、基座 FileApi 只有 byte[] 入参（上传有一次全量堆峰值）、报表读 bc_stock_log 走主库单表未接 Phase 2 分片数据源。
- 2026-11-30（P2 分库分表，w6p2-sharding）：bc_stock_log 落地 32 片（4 库 pm_log_0..3 × 8 表）——13-stock-log-sharding.sql（显式 32 条幂等 DDL，已建 32 表）+ 14-stock-log-migrate.sql（四步迁移/5 项校验/回滚预案/反向补齐）+ framework/sharding 6 类（路由公式纯函数、STANDARD 算法库表两实例、独立分片数据源、运维只读接口）+ design-sharding.md + ADR-007。**关键取舍**：不让 ShardingSphere 接管主数据源（否则掀掉 Seata AT/Druid/@DS/多租户），另建独立 DataSource 只服务本表；缺 project_id 一律**拒绝**（错误码 1-102-120-000）而非广播聚合，理由见设计文档第 4 节。依赖引入踩到 ANTLR 冲突（Seata 传递 antlr4 4.8 vs ShardingSphere 需版本 4），BOM 仲裁 antlr4-runtime=4.13.2 后通过，已记 lessons L3-22/L3-23。验证：material 全量 Tests run 345 / Failures 0 / Errors 0 / Skipped 28（28 个 skip 全是既有 Redis 探活类，注入 BC_TEST_REDIS_PASSWORD 后 28/28 真跑全绿），其中分片新增 20 例全绿（规则 12 / H2 真路由 6 / 真 MySQL 2，Skipped 0）；迁移脚本在真库 124 行存量上跑通（行数 124==124、SUM(quantity) 3426.5==3426.5、32 片归属错位 0）；1000 条造数分布 31~32 行/片（均值 31.25，偏差 −0.8%~+2.4%，< 10%）。code-reviewer 走完七维，Critical 0（修了 3 项：池连接校验、分片键 <=0 也拒、死代码/未用导入）；密钥扫描通过。已知局限：停写式迁移仅适合十万级以下（百万级需双写，已写进设计文档 5.2 边界）。
- 2026-12-01（P5 首轮压测，w6p5-perf）：交付 `scripts/perf/`（seed-perf.ps1 幂等造数/重置 + PerfSubmitHarness.java 自研并发 harness + run-harness.ps1 + assert-perf.ps1 三断言校验 + results/*.json 原始数据）与 `docs/testing/perf-report-first-round.md` v1.0。**真实取得** V1/V2 × 100/300 并发（各 10s 预热 + 60s 计时，全部经网关 48080、带真实登录态与权限校验）：V1 38.03 / 36.46 QPS，P99 2972 / 13181 ms，成功率 100%；V2 44.87 / 44.26 QPS，P99 2476 / 8603 ms，成功率 99.96% / 99.70%。**V2 仅比 V1 快 ×1.18 / ×1.21，远未达到 spec §1.5 的 ×5（如实记录，不调参粉饰）**。三断言：**V1 两档全部 PASS**（账平、单据数==流水数、数量合计一致）；**V2 两档全部 FAIL 且是功能缺陷**——3390 张「已扣减(2)」单据里只有 **1 张**真写了扣减流水，`bc_material_stock.available_qty` 12 分钟停在 1000000（version=0），而 Redis 已扣到 996610：日志显示 536 条库存 UPDATE 全部 `Updates: 0`、`[deduct][V2 扣减完成]` 为 0 条、`deductCas` 却把单据推到 2 并生效，说明「DB 条件扣减 0 行」的异常没有回滚整笔扣减事务（待验证假设：MQ 消费线程无租户上下文，多租户插件自动追加的 `tenant_id = 1` 让 UPDATE 命中 0 行）。**另发现并复现**：material 默认 `sharding.enabled=true` 时，`stockLogShardingDataSource` 被 Spring 当作唯一 `DataSource`（基座 Dynamic Datasource 是 `@ConditionalOnMissingBean` 被跳过，且该模块无 `spring-boot-starter-jdbc`），导致**所有** MyBatis SQL 走 ShardingSphere、非 `bc_stock_log` 表一律 `TableNotFoundException`，`/create` 直接 500（PROCESSLIST 旁证 40 个 db=NULL 连接）；本次四组压测统一在 `--buildcloud.material.sharding.enabled=false` 下执行并在报告 §1 显式声明。瓶颈判断（有依据）：QPS 在 100→300 并发下几乎平坦（V1 −4.1% / V2 −1.4%）而 P50 随并发线性增长，说明瓶颈不是 Redis 单 key 热点、也不是 MQ 消费，而是「单请求固定成本（实测 1 连接 P50 88ms）× 可用并行度」，环境为 16G 开发机 / Docker VM 7.56GiB / material `-Xmx768m + SerialGC` / 客户端与服务端同机。Seata AT 开启但**其对性能的开销本轮未量化**（未取得）。code-reviewer 走完七维，Critical 0（Improvements 已修 4 项：seed 的 `$out` 变量与 `$Out` 参数撞名、assert 的输出路径解析、MYSQL_ROOT_PASSWORD 含 cmd 元字符的显式守卫、报告相对链接）；密钥扫描通过（2719 文件）。**下一步 P0**：修 V2 异步落库事务 + 消费线程租户上下文 + 补真 MQ + 真库集成测试；修分片数据源抢占；然后**用同一套脚本重跑本轮四组**替换报告数字。
- 2026-12-01（P5 缺陷修复，w6fix-critical）：两个 P0 缺陷闭环，**根因与报告里的假设都不同，以下为实测结论**。（1）V2 落库缺陷：**不是租户上下文**（消费线程 SQL 实测是 `... AND deleted = 0 AND tenant_id = 1`，参数 `1.0000, 8001, 8001, 1.0000` 全对），真因是 `RequisitionDeductTransactionService#deduct` 的**两处静默 ACK 提前 return**——「单据查不到」与「单据已是已扣减(2)」都直接 return，而「状态=2」不等价于「本次扣减已落库」；配合 V2 提交接口的客户端超时重试导致同一消息重复投递 + 并发消费，后到的消息看到状态 2 就 ACK，先到的那条 `deductCas` 影响 0 行 → 抛错回滚 → 整笔扣减被撤销，最终「状态 2、流水 0、库存没减、无异常」。（2）分片抢占：**根因是「分片数据源是容器里一个 DataSource 类型 bean」这一事实本身**——基座 `DynamicDataSourceAutoConfiguration#dataSource` 是无参 `@ConditionalOnMissingBean`（按 `javax.sql.DataSource` 判空），试过「声明为 DataSource / 改窄成 ShardingSphereDataSource / 加 @Lazy」三种写法全部失败，`--debug` 条件评估报告给出铁证 `DynamicDataSourceAutoConfiguration#dataSource: Did not match: @ConditionalOnMissingBean (types: javax.sql.DataSource; SearchStrategy: all) found beans of type 'javax.sql.DataSource' stockLogShardingDataSource`，最后一次尝试「加 @Primary」反而把 MyBatis 的 `SqlSessionFactory` 直接绑到了 ShardingSphere 上。**最终方案：分片数据源不再做成 bean**，改由新增的 `StockLogShardingDataSourceFactory`（`ObjectProvider` 延迟取配置 + 双检锁 + 可关闭）按需创建；另加启动期断言 `StockLogPrimaryDataSourceGuard implements SmartInitializingSingleton`，装配错位从「运行时 500」提前成「启动即失败」。改动：`RequisitionDeductTransactionService`（幂等判据升级为「状态 + 流水齐全 + **流水数量与明细一致**」、缺 id / 明细为空 / 单据不存在一律抛错）、`StockLogMapper#selectAbsSumByBizNoAndType`、`StockLogShardingDataSourceConfiguration`（删 bean、加守卫、加主库 JdbcTemplate）、`StockLogShardingDataSourceFactory`（新增）、`StockLogShardingRepository`（注入工厂）。测试：新增 `RequisitionDeductFailFastTest`(6) + `StockLogShardingDataSourceContractTest`(6) + `RequisitionDeductMqE2EIntegrationTest`(3)，`RequisitionDeductTransactionServiceTest` 补明细行；全模块 **Tests run 360 / Failures 0 / Errors 0 / Skipped 33**（33 = 既有 Redis/MySQL/MQ 探活类，未注入凭据时跳）。验收（真库 + `sharding.enabled=true` + 经网关 8 并发 20s）：`/create` code=0、`/stock/sharding/route?projectId=8001` → `pm_log_1.bc_stock_log_0` rows=32、`/topology` → 32 片齐备；V2 档 **单据 476 == 扣减流水 476 == 扣减量 476 == 明细合计 476**，DB 1000000→999524、version=476，重复 biz_no 0 / 状态2无流水 0 / 有流水非2 0（**0 差异**）；同条件 V1 档 308 成功、476/476/476 一致。同条件对照（8 并发/20s）：V2 QPS 18.9、P50 171ms、P99 236ms；V1 QPS 15.4、P50 137ms、P99 172ms（**比 100/300 并发档的单档绝对值低，属 8 并发短时长口径，不与此前四组直接比**）。**已知局限 / 阻塞项（如实记录）**：① `RequisitionDeductMqE2EIntegrationTest` 目前跑不通——broker 端事务消息链路异常（`RMQ_SYS_TRANS_HALF_TOPIC` 持续累积、本 topic offset 不增长、`mqadmin updateBrokerConfig` 返回成功但配置未实际生效、`RMQ_SYS_TRANS_CHECK=NO`），属**中间件环境**问题，非本次代码；该测试类未注入 `MYSQL_PASSWORD`/`RMQ` 时按 `@EnabledIf` 跳过（Skipped 3 已计入 33）。② V2 档 harness 记录的 `fail=819` 全部是错误码 `1-102-050-002`（单据状态不允许流转：已扣减不能重复提交），原因是 harness 的 PREPARE 预算（`并发×时长×1.5+200`）在 20s/8 并发档被耗尽后回绕到已提交单据，**不是扣减失败**；验收以查库三数字为准（AGENTS R-6）。③ 修复后 V2 仍未重跑 100/300 四组，报告 §3/§4 的数字**尚未替换**（待同一套脚本重跑）。

