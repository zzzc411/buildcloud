# 设计：分布式事务（Seata AT）— 审批通过回调链路的跨服务一致性

| 项 | 内容 |
| --- | --- |
| 文档编号 | design-seata |
| 对应 spec | v1.2 §6.4（分布式事务 Seata AT）、§6.1（V1/V2 申领链路）、§5.3（审批回调） |
| 对应计划 | `docs/plans/plan-w6-consistency-report.md` Phase 1 |
| 决策记录 | ADR-006（引入 Seata 客户端的理由与影响面） |
| 落地代码 | `buildcloud-material-server`：`service/seata/SeataOutboundService(Impl)`；`buildcloud-project-server`：`controller/rpc/cost/ProjectCostRpcController` + `service/cost/ProjectCostServiceImpl` |
| 建表脚本 | `sql/buildcloud/11-undo-log.sql`（框架表）、`sql/buildcloud/12-project-cost.sql`（业务表） |
| 状态 | W6-P1 落地；W6-P4（Phase 4 定稿）复核补「替代方案与取舍」章节与数字出处标注（见 §10） |
| 数字口径 | 本文的性能/规模数字**不是**压测数据。§7 的实测数字全部是功能验证记录（单测 `Tests run` 四数字、真 TC 端到端断言值），出处为**本节 §7 自身**；**Seata 带来的性能开销本轮未量化**。压测口径的数字只能出自 `docs/testing/`（AGENTS R-6），本文不引用、也不主张任何吞吐结论。 |

> 阅读顺序建议：§2 场景（为什么需要它）→ §3 AT 原理（它怎么做到）→ §4 取舍（为什么是它）→ §5 全局锁（它的代价）→ §6 线上问题（它怎么坏）。

---

## 1. 一句话结论

**审批通过后的「出库扣库存 + 项目成本归集」是唯一一条必须强一致的跨服务写链路，用 Seata AT；高并发的申领提交链路继续用 RocketMQ 事务消息 + 对账兜底，不引入全局锁。** 两类链路的划分依据不是"哪个技术更好"，而是**同一笔业务能不能容忍短暂不一致、以及它的写入频率**。

---

## 2. 场景与时序

### 2.1 为什么这条链路非强一致不可

材料出了库，项目成本就必须相应增加。两者分属两个服务（`buildcloud-material` / `buildcloud-project`）、两个写资源。

| 如果不一致 | 后果 | 能不能事后发现 |
| --- | --- | --- |
| 库存扣了、成本没加 | 项目成本**永久偏低** → 材料消耗报表、项目毛利全错 | 难：库存账与流水是平的（`available_qty == SUM(quantity)` 成立），只有和成本表对照才看得出 |
| 成本加了、库存没扣 | 成本偏高、库存虚高 | 难：同上，且虚高库存会继续被申领，错误被放大 |

注意第一列的两个"平"：**既有的对账 Job（W5-P4）只能发现"库存与流水之间"的不一致，发现不了"库存与成本之间"的不一致**——那是两张表、两个服务、两个库的账。这就是必须用分布式事务（或等价的补偿机制）而不是靠对账兜底的原因。

### 2.2 时序图（正常路径 + 失败路径）

```mermaid
sequenceDiagram
    autonumber
    participant BPM as bpm-server（审批中心）
    participant MAT as buildcloud-material<br/>（发起方 TM/RM）
    participant TC as Seata TC<br/>bc-seata:8091
    participant PRJ as buildcloud-project<br/>（参与方 RM）
    participant DB as MySQL<br/>ruoyi-vue-pro

    BPM->>MAT: POST /rpc-api/buildcloud-material/requisition/update-audit-status（审批通过）
    Note over MAT: RequisitionApprovalListener → 出库动作
    MAT->>MAT: SeataOutboundService#outboundAndAccumulateCost<br/>@GlobalTransactional（入口）

    rect rgb(240,248,255)
    Note over MAT,TC: 一阶段：执行分支 + 记录镜像
    MAT->>TC: begin（申请全局事务 XID）
    TC-->>MAT: XID = 127.0.0.1:8091:xxxx
    MAT->>DB: ① 本地事务：UPDATE bc_material_stock（条件扣减）<br/>+ INSERT bc_stock_log（biz_type=2）
    MAT->>DB: 写入 undo_log(branch A)：扣减行的前/后镜像
    MAT->>TC: register branch A（带全局锁：锁住该库存行）
    MAT->>PRJ: ② Feign POST /rpc-api/buildcloud-project/cost/accumulate<br/>请求头 TX_XID=<XID>
    PRJ->>PRJ: Seata HTTP 拦截器绑定 XID（同一全局事务）
    PRJ->>DB: UPDATE/INSERT bc_project_cost（原子累加，金额=数量×单价）
    PRJ->>DB: 写入 undo_log(branch B)：成本行的前/后镜像
    PRJ->>TC: register branch B（带全局锁：锁住该成本行）
    PRJ-->>MAT: CommonResult.success(累计金额)
    end

    alt 两个分支都成功
        MAT->>TC: commit（二阶段·提交）
        TC-->>MAT: 通知各分支提交
        TC-->>PRJ: 提交
        Note over MAT,PRJ: 二阶段·提交是**异步**的：分支各自的本地事务早已提交，<br/>这里只是"释放全局锁 + 异步删 undo_log"
        Note over MAT: 返回 SeataOutboundResult（globalCommit=true）
    else 参与方失败（如演示开关 throwWhen=true）
        PRJ-->>MAT: 异常（code=1-100-040-002）
        MAT->>MAT: 本地事务 rollback（库存、流水一并撤销）
        MAT->>TC: rollback（二阶段·回滚）
        TC->>TC: 按 XID 反查分支注册表
        TC->>PRJ: 二阶段·回滚：按 undo_log 前镜像反向 SQL
        PRJ->>DB: 还原 bc_project_cost 并删除 undo_log
        TC->>MAT: 二阶段·回滚：按 undo_log 前镜像还原库存行
        MAT->>DB: 还原 bc_material_stock（available_qty +30, version-1）
        Note over BPM,MAT: 回调返回失败；BPM 侧看到的是「出库失败」，<br/>**库存与成本都保持出库前的状态**
    end
```

### 2.3 关键代码位置与"必须对的三处"

| # | 必须对 | 位置 | 错了会怎样 |
| --- | --- | --- | --- |
| 1 | `@GlobalTransactional` 在**被 Spring 代理的 @Service** 上 | `SeataOutboundServiceImpl` | Seata 2.6 不增强 `@Bean` 方法定义的 Bean——写在配置类里等于没写 |
| 2 | 数据源被 Seata 代理：`spring.datasource.dynamic.seata: true` + 该数据源 `seata: true` + `seata.enable-auto-data-source-proxy: false` | `application-local.yaml` | 本地 SQL 不产生 undo_log → 回滚时 TC 发现"没有分支可回滚"，**静默成功**（最危险） |
| 3 | XID 透传：发起方 `seata.client.http.interceptor-enabled` + 参与方拦截器 | `application.yaml`（两侧） | 参与方起**独立**本地事务并提交，发起方回滚时它已落地 → 成本多算，且 project 日志无异常 |

三处中的第 2、3 条都不会报错，只会让"分布式事务"退化成普通调用。这也是本 Phase 的验证不用单测、而用真 TC + 两服务实测的原因（见 §7）。

---

## 3. AT 模式原理

### 3.1 一阶段：业务 SQL + undo_log（同一本地事务）

AT 的名字来自 "Automatic Transaction"——它的目标是**让业务代码感觉不到分布式事务**。做法是给数据源套一层代理（`DataSourceProxy`），拦截 JDBC：

```
一阶段（每个参与方各自、独立、本地事务内）：
  1. 解析业务 SQL，取出涉及的行与主键
  2. SELECT 这些行的当前值            → 前镜像 beforeImage
  3. 执行业务 SQL（UPDATE bc_material_stock SET available_qty = ...）
  4. SELECT 这些行的新值              → 后镜像 afterImage
  5. INSERT undo_log(xid, branch_id, rollback_info = 前后镜像 JSON, log_status=0)
  6. 向 TC 注册分支（同时申请这一行的**全局锁**）
  7. 本地事务 COMMIT（业务改动**真的提交了**，不是挂着等）
```

第 7 步是 AT 与 XA 的根本区别：**XA 在二阶段完成前一直持着本地事务（锁着行，连接不放）**，AT 一阶段就提交了，只把"反悔的凭据"（undo_log）留在库里。这就是 AT 吞吐好、对业务侵入小的原因，也是它"不满足严格隔离"的根源。

### 3.2 二阶段

| | 提交 | 回滚 |
| --- | --- | --- |
| 做什么 | ① 把 undo_log 的 `log_status` 置 1（防御性：标记"全局锁已释放、不再保证可回滚"）；② **异步**批量删除 undo_log；③ 释放全局锁 | ① 按 `(xid, branch_id)` 读 undo_log；② **校验后镜像**（`afterImage`）是否仍与库里一致；③ 用**前镜像**生成反向 SQL 并执行；④ 删 undo_log；⑤ 释放全局锁 |
| 阻塞业务吗 | 不阻塞（业务早已提交） | **会**：反向 SQL 要在该行上抢本地锁 |
| 失败怎么办 | 重试（删除失败无副作用） | 重试到成功；仍失败则进"重试队列"并告警（见 §6.4） |

**为什么回滚前要校验后镜像**：如果这一行在"一阶段提交"和"二阶段回滚"之间被别的（非全局）事务改过，直接用前镜像覆盖会把别人的改动冲掉。校验不一致就拒绝回滚并抛 `BranchRollbackFailed_UnretriableException`——这是 AT 的"脏写保护"，也是它必须靠**全局锁**才能工作的原因。

### 3.3 四个 AT 特有的边界概念（面试高频）

| 概念 | 定义 | 本项目怎么防 |
| --- | --- | --- |
| **脏写（Dirty Write）** | 全局事务 A 改了某行；另一个**非全局**事务 B 又改了同一行；A 回滚时把 B 的改动覆盖回去 | 全局锁（§5）+ 后镜像校验；业务上要求"同一行的写都在全局事务里" |
| **脏读（Dirty Read）** | 全局事务 A 改完（一阶段已提交）还没提交全局，别的事务读到了 A 的中间值 | **AT 不防脏读**（默认读已提交）；本项目靠"业务上没人读库存中间值"规避——真正的读都走 Redis 可用量 + 读接口不参与决策 |
| **不可重复读** | 同一全局事务内两次读同一行，值不同（因为别的分支一阶段提交了） | 同脏读：不防。需要时用 `@GlobalLock + SELECT ... FOR UPDATE` 把读也纳入全局锁 |
| **悬挂（Hanging）** | 二阶段回滚先到（因为分支还在一阶段路上），之后一阶段再提交，留下一个"没人回滚的分支" | TC 记录"该分支已回滚"，迟到的一阶段提交会被拒绝；Seata 内部用 `branch_session` 状态机 + 全局锁的 `branch_id` 校验 |

---

## 4. AT vs 事务消息 vs 本地消息表：为什么这样选

### 4.1 对照表

| 维度 | **Seata AT** | **RocketMQ 事务消息** | **本地消息表 + 定时投递** |
| --- | --- | --- | --- |
| 一致性强度 | **强一致**（全局回滚，最终两个服务必然同成败） | 最终一致（下游消费成功为止） | 最终一致（投递成功为止） |
| 一致性时延 | 毫秒级（同步） | 秒级～分钟级（含重试） | 秒级～分钟级（轮询间隔决定） |
| 业务侵入 | **极低**：一个注解 + 普通 SQL，无补偿代码 | 中：half 消息 + 本地事务 + 回查接口 | 中高：消息表 + 投递器 + 消费端幂等 |
| 吞吐 | 受**全局锁**限制：同一行串行；TC 是单点瓶颈（可集群） | 高（异步解耦） | 高（异步），但消息表与业务表争同一库的写 |
| 隔离性 | 读已提交 + 全局锁；不满足严格隔离 | 无事务语义，靠幂等 | 无事务语义，靠幂等 |
| 失败处理 | TC 自动重试回滚，无需人工 | 消费失败重试 → 死信 + 人工/补偿 Job | 投递失败重试 → 告警 + 人工 |
| 运维复杂度 | 高：多一个 TC 组件（要保证 TC 高可用，否则事务挂起） | 低：MQ 本来就有 | 低：纯应用 + DB |
| 与既有架构的关系 | 新增 TC + 每个库一张 undo_log | **已有**（W5-P2 已落地生产消费） | 需新建消息表 |
| 适合的链路 | 低频、同步、业务上必须立刻一致 | 高频、可异步、能接受秒级延迟 | 无 MQ 时的替代品 |

### 4.2 本项目的划分（哪些用 Seata、哪些用 MQ，理由）

| 链路 | 频率 | 能否容忍秒级不一致 | 选型 | 理由 |
| --- | --- | --- | --- | --- |
| **审批通过 → 出库 + 项目成本归集** | 低（一张申领单一次） | **不能**：回调返回"成功"就意味着库存和成本都已记账，否则前端/账务无法解释 | **Seata AT** | 频率低 → 全局锁争用可以忽略；必须强一致 → AT 的零补偿代码是最大收益 |
| **退料 → 回库 + 成本冲回** | 低 | 不能（同上） | **Seata AT** | 与出库是同一个事务形状的逆运算，复用同一套机制，不需要第二套方案 |
| **申领提交（V2：Redis 预扣 → 事务消息 → 异步扣库存）** | **高**（压测目标 1000 并发） | **能**：用户看到"已提交"，几秒后落库完全可接受 | **RocketMQ 事务消息** | 若改成 AT，同一物料行的全局锁会把 1000 并发压成串行——**这正是 V1 行锁对照组要证明的瓶颈**，用 AT 等于把 V1 的缺点换了一个位置保留下来 |
| **超时关单 / 对账修复** | 定时 | 能 | **本地事务 + 定时任务** | 本身就是"补偿器"，不需要事务语义 |

一句话取舍：**AT 买的是"代码不用写补偿"，付的是"全局锁 + 一个 TC"；只有在写入频率低到锁不成瓶颈时这笔交易才划算。**

### 4.3 为什么不用 TCC

TCC 需要为每个参与方写 try/confirm/cancel 三个方法，cancel 必须**幂等 + 防悬挂 + 防空回滚**（三件都需要额外状态字段与判重）。本项目只有两条链路、两个参与方，写 TCC 的成本远高于 AT 带来的那点性能收益；而 TCC 的这些防护代码恰恰是最容易写错、最难测的部分。

### 4.4 对账 Job 的角色（不是替代品，是保险）

spec §6.4 要求"保留本地消息表 + 对账 Job 作为最终一致性兜底"。本项目的对账 Job（W5-P4）当前比对的是 **Redis 预扣 vs DB 流水**（D1/D2/D3），**不覆盖"库存 vs 成本"**。因此本 Phase 的兜底是分层的：

1. 第一层：Seata AT（主机制，强一致）；
2. 第二层：TC 的二阶段重试队列（框架内建，见 §6.4）；
3. 第三层（**待补，W7 范围**）：给对账 Job 加一个 `D4：项目成本 vs Σ(bc_stock_log 出库金额)` 的比对维度。这一层需要"流水带金额"或"成本表有来源流水号"，涉及 `bc_stock_log` 加列（AGENTS R-4：改表需确认），故不在本 Phase 擅自实施，已登记为已知未闭环项。

### 4.5 替代方案与取舍（决策点 × 备选 × 为什么不选）

> 本章按 plan-w6 Phase 4 的验收要求补齐（原文只有 §4.1~§4.4 的叙事，缺一张"决策点 → 选了什么 → 替代方案 → 为什么不选"的速查表，面试追问与技术选型复盘时最需要它）。所有条目都可回溯到 ADR-006 与 §4.1~§4.4。

| 决策点 | 选了什么 | 替代方案 | 为什么不选 |
| --- | --- | --- | --- |
| 事务模式 | **Seata AT** | TCC | 两条链路、两个参与方，写 try/confirm/cancel 的成本远高于 AT 的收益；cancel 要幂等+防悬挂+防空回滚，是最难测的部分（§4.3） |
| 事务模式 | **Seata AT** | XA | XA 二阶段完成前一直持本地事务（锁行、不放连接），吞吐与连接占用都差一个量级，而本项目这条链路虽然低频但也跑在生产库上 |
| 事务模式 | **Seata AT** | SAGA | 需要为每个正向动作写补偿；AT 的 undo_log 是框架自动生成的前后镜像，零补偿代码正是选它的原因（ADR-006「不引入 TCC/SAGA/XA」） |
| 客户端坐标 | **`org.apache.seata:seata-spring-boot-starter` 2.6.0** | `spring-cloud-starter-alibaba-seata` / 旧 `io.seata` 坐标 | SCA BOM 不托管该 groupId；2.x 已迁到 `org.apache.seata`；两套坐标并存会让同名的 `io.seata.*` 类出现两份（ADR-006 §1） |
| 数据源代理 | **Dynamic Datasource 代理 + `enable-auto-data-source-proxy: false`** | 让 Seata 自己代理 | 两层代理 = 同一个 DataSource 被包两次，undo_log 写两份、回滚时找不到分支（ADR-006 §3） |
| TC 发现 | **`registry.type: file` + grouplist 直连** | 把 TC 注册进 Nacos | 本地单 TC，直连少一层故障点；生产应改 Nacos（§6.1、ADR-006 §4） |
| TC 存储 | **`STORE_MODE=file`（仅开发）** | db / redis 存储 | file 重启丢会话，只适合本地；生产必须 db/redis + 集群（§6.1） |
| 哪些链路走 AT | **低频强一致链路（出库扣减 + 成本归集、退料冲回）** | 所有写链路统一用 AT | 高频申领链路走 AT 等于把 V1 的行锁缺点换个位置保留（全局锁串行化），见 §4.2 |
| 哪些链路走 MQ | **高频、可异步（申领提交）** | 统一用 Seata | 同上；且 tc 单点故障面不该覆盖高频链路 |
| 跨服务调用方式 | **Feign + `TX_XID` 透传** | 把两个写点合成一个本地事务（同库） | 违反服务边界（成本是 project 域数据），且分库后立即失效（ADR-006 备选表最后一行） |
| 兜底层级 | **AT → TC 重试队列 → 对账 Job（D4 待补）** | 只靠对账 Job | 对账只能发现"库存 vs 流水"的不一致，发现不了"库存 vs 成本"（两张表、两个服务），见 §2.1/§4.4 |
| 幂等责任 | **放在拥有状态的一方（material 的状态机 CAS）**；`accumulateCost` 不做 bizNo 判重 | 每个参与方各自判重 | `bizNo` 判错会漏记账，而 Seata 保证同一分支不重复执行（§6.3） |
| 参与方失败语义 | **异常或 `code != 0`（`ProjectCostRpcController` 无 try-catch，刻意）** | 参与方吞异常返回 success | 吞掉之后发起方会提交，成本永久少算且日志无异常——是最危险的一类退化（§8 检查表） |

---


## 5. 全局锁与隔离级别

### 5.1 全局锁是什么

一次全局事务写某一行时，TC 会为该 `(表, 主键)` 登记一把**全局锁**，直到全局事务结束（提交/回滚完成）才释放。别的全局事务要写同一行，必须等——**即使它们在不同数据库实例、不同服务里**。

```
全局事务 A：UPDATE bc_material_stock WHERE id = 100     → TC 登记锁 (bc_material_stock, 100)
全局事务 B：UPDATE bc_material_stock WHERE id = 100     → 阻塞，直到 A 全局结束
```

### 5.2 隔离级别（官方口径 + 本项目的实情）

| 隔离级别 | 脏写 | 脏读 | 不可重复读 | 幻读 |
| --- | --- | --- | --- | --- |
| 读未提交 | ✗ | ✓ | ✓ | ✓ |
| **读已提交（本项目）** | ✗ | ✓ | ✓ | ✓ |
| 可重复读 | ✗ | ✗ | ✗ | ✓ |
| 串行化 | ✗ | ✗ | ✗ | ✗ |

> ✓ = 有该问题；✗ = 无该问题。AT 的默认隔离是**读已提交**（因为一阶段就提交了本地事务）。

本项目对"不防脏读/不可重复读"的实际应对：

- **读路径不参与事务决策**：库存可用量的读走 Redis（`pm:stock:{pid}:{mid}`，V2 预扣口径），不读 `bc_material_stock` 的中间值；
- **成本只做累加，不做"读-判断-写"**：`amount = amount + ?` 是盲目写（blind write），没有"基于旧值做判断"的读，因此脏读影响不到它的正确性；
- **若将来需要"读后写"的全局判断**（例如"成本超预算则拒绝出库"），必须用 `@GlobalLock + SELECT ... FOR UPDATE` 把读也纳入全局锁，并在文档里单独标注。

### 5.3 什么时候全局锁会成瓶颈（面试必答）

按"影响从大到小"排：

1. **热点行**：大量全局事务写同一个主键。本项目最可能的是"同一项目同一成本类型"（热项目的高频出库会连续累加同一行 `bc_project_cost`）。**当前不构成问题**：出库是低频动作（一张申领单一次，且要人工审批）。
2. **长事务**：全局事务里夹了慢操作（HTTP 调用、大计算、等待人工审批）。全局锁的持有时间 = 整个全局事务时长，一个 30 秒的 RPC 就锁 30 秒。**规避**：`SeataOutboundServiceImpl` 里只做"本地 SQL + 一次 Feign"，**不在全局事务内做任何非必要 IO**；绝不在全局事务里等审批（审批是另一个流程，回调才进事务）。
3. **高并发同一链路**：即使每笔业务写不同行，TC 的 `register branch` 也是串行化操作。本项目申领链路的 1000 并发**故意不走 AT**（§4.2）。
4. **范围查询写**（`UPDATE ... WHERE project_id = ?` 命中多行）：全局锁按主键逐行申请，行数×锁数会放大开销。本项目出库与成本累加都是**按主键/唯一键定位单行**。

**压力测试口径（待 W6 Phase 5 实测）**：若要把出库链路加速到高并发，方案是"出库改为异步（MQ）+ 成本归集异步"，即把这条链路从 AT 降级为事务消息——取舍与 §4.2 一致。

> **现状更新（W6-P5 首轮压测事实）**：首轮压测在 `seata.enabled=true` 下执行（`docs/testing/perf-report-first-round.md` §1），报告 §7 明确记录**「Seata AT 对性能的开销本轮未量化」**，并把它列为 P2 待办（同一档跑两次、只差 `seata.enabled`）。因此**本节的全局锁理论不是实测结论**，任何"AT 比事务消息慢多少"的说法都属于未验证假设，面试时应如实说"未测"。同理，首轮压测的 V2 数据本身受落库缺陷影响（同报告 §5.1），**不构成对链路选型的性能证据**。

---

## 6. 线上出问题怎么办

### 6.1 TC 挂了

| 阶段 | 现象 | 影响 | 处置 |
| --- | --- | --- | --- |
| **发起新事务时 TC 不可用** | `@GlobalTransactional` 方法入口 `begin` 失败，抛 `TransactionException` | 出库**整体失败**（本地也没写），业务方看到明确错误 → 快速失败，不会产生脏数据 | 修 TC；若长时间不可用，可临时用配置把出库链路切到"仅本地事务 + 人工补偿"（需改代码或加开关，**不在本 Phase 实现**） |
| **一阶段已完成、二阶段提交时 TC 挂了** | 各分支的本地事务**已经提交**（数据是对的！），只是 undo_log 没删、全局锁没释放 | **业务无感知**（数据一致）；但 undo_log 会堆积、全局锁残留 | TC 恢复后重放提交/回滚；等待期间同一行的其他全局事务会被阻塞 |
| **一阶段已完成、二阶段回滚时 TC 挂了** | 分支已注册、待回滚 | 被回滚的那笔业务停在"一阶段已提交"（**不一致状态**） | TC 恢复后自动重试回滚；这是 AT 的关键风险窗口——**回滚必须最终成功**，否则数据永久不一致 |

**结论：TC 是新的单点，必须高可用。** 本项目本地用 `STORE_MODE=file`（重启会丢会话文件，仅供开发）；生产应改成 `db` 或 `redis` 存储模式 + TC 集群 + 与业务服务同等的监控告警。

### 6.2 undo_log 膨胀

| 原因 | 现象 | 处置 |
| --- | --- | --- |
| 二阶段提交是**异步删**，写入速率 > 删除速率 | 表行数持续高位、表空间增长 | 正常现象，设阈值告警（如 > 10 万行或最早 `log_created` > 1 小时）；调大 TC 的 `server.undo.logDeletePeriod` 以外的参数可按官方文档调整 |
| 大量全局事务**长期不回滚也不提交**（TC 丢会话 / 业务侧 hang） | `log_status=0` 且 `log_created` 很旧的行 | **不要直接 DELETE**（会让那些事务永久无法回滚）；先查 TC 的 `global_table`/`branch_table` 有无对应 xid，确认已无会话后再清理 |
| 二阶段回滚反复失败 | `log_status=0` 的行长期存在 + 告警 | 用 `log_modified` 定位，结合 TC 日志的 `BranchRollbackFailed` 排查（通常是"后镜像与库值不一致"，即有人绕过了 AT 改了同一行） |
| 忘记建表 | 本地事务提交时报 `Table 'xxx.undo_log' doesn't exist` | 见 §8 的"每库一张"检查 |

**监控 SQL（可直接用于告警）**：

```sql
-- ① 行数（> 10 万告警）
SELECT COUNT(*) FROM undo_log;
-- ② 最老的未清理记录（> 1 小时告警）
SELECT MIN(log_created) FROM undo_log;
-- ③ 长时间未处理的分支（回滚卡住的第一现场）
SELECT xid, branch_id, log_status, log_created, log_modified
  FROM undo_log WHERE log_created < NOW() - INTERVAL 10 MINUTE ORDER BY log_created LIMIT 50;
```

### 6.3 悬挂（Hanging）与空回滚（Empty Rollback）

这两个概念在 **TCC** 里需要业务自己防，在 **AT** 里由框架处理——但知道它们在哪一层被处理，是面试与排障的关键。

| 问题 | 定义 | AT 里由谁处理 | 本项目的额外防护 |
| --- | --- | --- | --- |
| **空回滚** | 二阶段回滚到达时，一阶段**还没执行**（分支没注册、没写过数据） | TC 判定"无此分支"直接返回成功；不会执行任何反向 SQL | 无（不需要）：参与者（project）的方法本身不做"预占"，只在被调用时写一行成本 |
| **悬挂** | 二阶段回滚**先于**一阶段提交到达（一阶段消息延迟），之后一阶段又提交了，留下无人回滚的数据 | TC 保留分支状态，迟到的一阶段注册/提交会被拒绝并回滚 | 参与者不缓存"待回滚"状态，因此没有可被"悬挂"的中间态 |
| **重复回滚 / 重复提交** | 同一分支二阶段被调用多次 | 回滚依赖 `(xid, branch_id)` 唯一定位 undo_log，删掉后再来就"找不到"→ 幂等 | 无（不需要） |

**与本项目已有一处易混淆的幂等**：`ProjectCostServiceImpl#accumulateCost` **不做**基于 `bizNo` 的判重（原因写在类注释里：`bizNo` 判错会漏记账，而 Seata 保证同一分支不重复执行）。业务级的"不重复出库"由 material 侧状态机 CAS 保证——**幂等责任放在拥有状态的这一方**。

### 6.4 二阶段失败的重试与人工兜底

```
TC 二阶段回滚失败
  → 进入 TC 的重试队列（默认持续重试）
  → 仍失败：TC 日志 BranchRollbackFailed，分支数据留在库里
  → 人工介入：
     ① 查 undo_log 拿到 (xid, branch_id, 前/后镜像)
     ② 对比当前库值判断"该分支是否真的需要回滚"（后镜像校验会告诉你是否已被人改过）
     ③ 用前镜像手写反向 SQL 修复 → 再让 TC 重试（或直接删该 undo_log 记录并留档）
```

**纪律**：修复动作必须留档（哪条 xid、谁修的、改成什么），因为这是**绕过框架改数据**。本项目当前没有自动化这一层（W8 若上生产需补运维手册）。

### 6.5 一个本项目的真实坑（来自 lessons）

`bc_stock_log` 是 W6 Phase 2 的分库分表主表（按 `project_id` 4 库 8 表）。**一旦它分片，AT 对它的写入会在多个物理库里产生 undo_log**——每个分片库都要有 undo_log 表，且 Seata 的全局锁粒度仍是"逻辑表 + 主键"，跨片事务的锁与回滚成本都会上升。因此本 Phase 的 `SeataOutboundServiceImpl` **刻意只对"未分片"的两个写点建全局事务**（`bc_material_stock` + `bc_project_cost`），流水行 `bc_stock_log` 的写入虽在同一本地事务里（因此会被一并回滚），但分片化之后需要重新评估这条链路的形状。

> **W6-P4 复核（原登记为"Phase 2 的前置检查项"，现已闭环）**：Phase 2 的落地口径是**分片不接管主数据源**——业务写流水仍走基座主数据源的单表 `ruoyi-vue-pro.bc_stock_log`，分片数据源只服务于按 `project_id` 路由的读写与运维探测（`design-sharding.md` §6.3 / ADR-007）。W6-P5 期间又暴露并修掉了"分片数据源抢占主 `DataSource`"的 P0 缺陷（报告 §6.1 + plan-w6 进度日志），修复后 `sharding.enabled=true` 下本链路照常工作（8 并发验收通过）。**结论**：本条链路当前不需要跨片 undo_log；**若将来把流水写入切到分片数据源，则本条重新生效**——届时每个参与 AT 的物理库各需一张 `undo_log`（检查 SQL 见 §7.1），并需重跑本节的跨服务回滚验证。


---

## 7. 验证证据（本 Phase 实测）

> 数字与命令只出自实际执行记录；环境：Windows + JDK 17.0.21.1 + Docker Desktop，
> `bc-seata` 2.5.0.jdk17（`STORE_MODE=file`，8091）、`bc-mysql` 8.4（13306）、`bc-nacos` 3.0.3。

| 验证项 | 方法 | 结果 |
| --- | --- | --- |
| TC 可用 | `docker ps` / 日志 `Server started, service listen port: 8091` | healthy |
| undo_log 建表 | `sql/buildcloud/11-undo-log.sql` 在 `ruoyi-vue-pro` 执行 | 表存在，0 行（尚无全局事务） |
| 参与方正确性（累积/并发/演示失败/参数校验） | `ProjectCostServiceImplTest`（H2） | **Tests run: 12, Failures: 0, Errors: 0, Skipped: 0** |
| 发起方正确性（正常/失败回滚/防超卖/退料冲正） | `SeataOutboundServiceImplTest`（H2） | 见 §7.2 实测数字 |
| **跨服务全局回滚（真 TC + 真两服务）** | 见 §7.3 | 见 §7.3 |

### 7.1 两库 undo_log 的口径

本项目两个服务共用同一物理库 `ruoyi-vue-pro`，因此 **`undo_log` 只需一张**。若真分库（如 Phase 2 的 `pm_log_0..3`），**每个参与 AT 的物理库各需一张**，检查方式：

```sql
SELECT COUNT(*) FROM information_schema.tables
 WHERE table_schema IN ('ruoyi-vue-pro','pm_log_0','pm_log_1','pm_log_2','pm_log_3')
   AND table_name = 'undo_log';
-- 期望值 = 参与 AT 的库个数
```

### 7.2 单测四数字（2026-11-30 实测）

| 测试类 | Tests run | Failures | Errors | Skipped | 说明 |
| --- | --- | --- | --- | --- | --- |
| `ProjectCostServiceImplTest`（project，H2） | **12** | 0 | 0 | 0 | 参与方：首次累加 / 累加不覆盖 / 负数为冲回 / 多成本类型独立 / 20 线程并发不丢更新 / 演示失败不写库 / 参数校验 / api 常量与枚举一致 |
| `SeataOutboundServiceImplTest`（material，H2） | **15** | 0 | 0 | 0 | 发起方：正常路径 / 缺价按 0 / 参与方抛异常→本地回滚 / `code != 0`→本地回滚 / 返回 null→回滚 / 多行明细第二行失败整体回滚 / 库存不足 / 库存行不存在 / 空明细 / 负数量 / 退料冲正 / 退料失败回滚 / 10 线程并发不超卖 / 金额舍入 / 常量一致 |
| **合计** | **27** | **0** | **0** | **0** | `mvn -o -pl <module> test -Dtest=<Class>` |

> 单测**不连** TC、不连 project 服务（参与方用 `@MockBean` 替身），所以四条数字只能证明
> 「发起方本地事务的回滚语义」与「参与方自身的正确性」。跨服务全局回滚的证据在 §7.3。

### 7.3 端到端实测：真 TC + 真两服务 + 真 MySQL

**环境**：`bc-seata` 2.5.0.jdk17（容器内 8091，宿主机 8091）、`bc-mysql` 8.4（13306）、
`bc-nacos` 3.0.3、`buildcloud-project-server`（48084）、`buildcloud-material-server`（48085）。
两服务同一 `tx-service-group=buildcloud_tx_group`，同一 `SEATA_SERVER_ADDR=127.0.0.1:8091`。

#### 启动侧证据（Seata 真的接上了，不是"配了但没生效"）

```
# material 日志
GlobalTransactionScanner - Resource Manager is initialized. applicationId[buildcloud-material-server] txServiceGroup[buildcloud_tx_group]
GlobalTransactionScanner - The needed enhancement business beans are : [seataOutboundServiceImpl]
dynamic-datasource detect ALIBABA SEATA and enabled it
# project 日志
AbstractRMHandler - the rm client received response msg [RegisterRMResponse{...identified=true...}] from tc server
```

三个日志点分别证明：① RM 初始化且分组正确；② `@GlobalTransactional` 的 Bean **真的被增强**了
（没被增强 = 注解白写）；③ Dynamic Datasource 真的包上了 Seata 数据源代理。

#### 正常路径（全局提交）

```
POST /seata-demo/buildcloud-material/outbound
{"requisitionId":92001,"projectId":9920001,"items":{"1":30},"unitPrices":{"1":2.5},"throwWhen":false}
→ {"code":0,"data":{"amount":75.00,"availableAfter":[{"materialId":1,"quantity":30,"availableQty":70.0000}],"globalCommit":true}}
```

库侧（**原生 mysql 客户端旁观**，不是应用日志）：

| 表 | 结果 |
| --- | --- |
| `bc_material_stock`（pid=9920001, mid=1） | `available_qty=70.0000, version=1`（期初 100，扣 30） |
| `bc_stock_log` | 1 行：`biz_type=2, biz_no=OUT-92001, quantity=-30.0000, balance_after=70.0000` |
| `bc_project_cost`（pid=9920001, type=1） | `amount=75.00` |
| `undo_log` | 0 行（二阶段提交已异步删完） |

Seata 侧日志：

```
DefaultGlobalTransaction - Begin new global transaction [<TC 主机>:8091:7062494557641224193]
AbstractResourceManager  - branch register success, xid:..., branchId:7062494557641224194,
                           lockKeys:bc_stock_log:125;bc_material_stock:13
DefaultGlobalTransaction - [<TC 主机>:8091:7062494557641224193] commit status: Committed
RmBranchCommitProcessor  - rm client handle branch commit process:BranchCommitRequest{..., branchType=AT}
AbstractRMHandler        - Branch commit result: PhaseTwo_Committed
```

**`lockKeys` 那一行是 AT 的核心现场**：它同时列出了本服务在全局事务里改动的两张表的行
（`bc_stock_log:125` / `bc_material_stock:13`），说明 undo_log 与全局锁都是按**具体行**登记的。

#### 失败路径（参与方故意失败 → material 必须回滚）

```
POST /seata-demo/buildcloud-material/outbound
{"requisitionId":92002,"projectId":9920002,"items":{"1":40},"unitPrices":{"1":2.5},"throwWhen":true}
→ {"code":1102110001,"msg":"项目成本归集失败（项目 9920002，金额 100.00）：code=1100040002,
   msg=【演示】Seata 参与方故意失败，用于验证跨服务全局回滚（projectId=9920002，amount=100.00）"}
```

`code=1100040002` 是 **project 服务抛出的业务错误码**（`1-100-040-002` 去掉分隔符），
经 Feign 传回 material、被 material 翻译成 `1-102-110-001`——这条错误信息本身就证明了
「跨服务调用确实发生了，且失败原因被完整带回」。

库侧（同一 pid=9920002，期初库存 100）：

| 表 | 失败后 | 结论 |
| --- | --- | --- |
| `bc_material_stock` | `available_qty=100.0000, version=0` | **完全回滚**（连 version 都回到 0，说明那条 UPDATE 被整体撤销） |
| `bc_stock_log` | 0 行 | 流水没有残留 |
| `bc_project_cost` | 没有行 | 参与方在写库前就失败，未产生任何写入 |

Seata 侧日志：

```
DefaultGlobalTransaction - Begin new global transaction [<TC 主机>:8091:7062494557641224195]
DefaultGlobalTransaction - transaction ... will be rollback
DefaultGlobalTransaction - [<TC 主机>:8091:7062494557641224195] rollback status: Rollbacked
```

第三组对照：对**已有成本基线**的项目（pid=9920001，基线 75.00）再触发一次失败路径
（`throwWhen=true`，金额 20.00），失败后 `bc_project_cost` 仍是 `75.00`、库存仍是 `70.0000/version=1`
——证明回滚是"回到原值"而不是"清空"，且不会误伤同一行上的历史数据。

#### undo_log 观测结论（任务书要求"可观测"）

**回滚成功后 undo_log 行会被删除**，所以"回滚后还能查到记录"是错误口径。实测能观测到的是：

| 观测点 | 实测结果 | 含义 |
| --- | --- | --- |
| `undo_log` 表存在且可查 | `SELECT COUNT(*) FROM undo_log` 正常返回 | 缺表会让本地事务提交阶段直接失败 |
| 成功/回滚后 `log_status` 分布 | 空（0 行） | 二阶段清理完成，**没有残留未决分支** |
| 回滚是否真的执行过 | 见上面两个「库侧」表格 | 数据被还原 = 回滚真实发生的最终证据 |
| 一阶段真的写了 undo_log | `branch register success ... branchType=AT` + `lockKeys` | 分支注册 = undo_log 已落库（同一本地事务） |

若 `undo_log` 长期不为空（尤其 `log_status=0` 且 `log_created` 很旧），才是异常信号——见 §6.2 的三条监控 SQL。

#### 端到端验证**没有**做成自动化集成测试（诚实说明）

原计划用 `@SpringBootTest` + 真 MySQL/TC 把上面这套动作固化成 `SeataGlobalRollbackIntegrationTest`，
**但 Spring 上下文起不来**，实测卡在基座的循环依赖链：

```
BeanCurrentlyInCreationException: Error creating bean with name 'mvcResourceUrlProvider':
Requested bean is currently in creation
  ← PermissionCommonApi（Feign 代理）← securityFrameworkService('ss') ← tenantVisitContextInterceptor
  ← WebMvcAutoConfiguration ← ... （@SpringBootTest 的 MOCK 环境下）
```

试过的三种方案都被同一个根因挡住：`WebEnvironment.NONE`（缺 `AuthenticationConfiguration`）、
`MOCK` + `allow-circular-references=true`（仍是 `mvcResourceUrlProvider` 在创建中）、
只 `@Import` 局部 Bean（拿不到被 Seata 增强的代理，等于没测）。
**处置**：本 Phase 的端到端证据用「起真服务 + 调 HTTP + 原生 mysql 旁观」留档（即本节三组实测），
自动化集成测试登记为待补项（§9 #6），不硬凑一个随时会红的测试。

---

## 8. 落地清单与检查表

上线/交接前的检查表（每一条都可能"静默失效"）：

- [ ] 每个参与 AT 的物理库都有 `undo_log`（§7.1 的 SQL 期望值 = 库个数）
- [ ] 两侧 `seata.tx-service-group` **相同**（本项目 `buildcloud_tx_group`）
- [ ] 两侧 `SEATA_SERVER_ADDR` 指向同一个 TC
- [ ] `seata.enable-auto-data-source-proxy: false` + `dynamic.seata: true` + 业务数据源 `seata: true`（代理只有一层）
- [ ] 发起方有 `@GlobalTransactional`；**参与方没有**（加了会让参与方另起全局事务，回滚脱钩）
- [ ] TC 存储模式：本地 `file`，生产 `db`/`redis` + 集群
- [ ] undo_log 行数与最老记录时间的告警已配置（§6.2 三条 SQL）
- [ ] 参与方 RPC 失败必须是**异常或 code != 0**，不能被吞成 success（`ProjectCostRpcController` 里没有 try-catch，是刻意的）

---

## 9. 已知未闭环（交接给后续 Phase）

| # | 事项 | 归属 | 说明 |
| --- | --- | --- | --- |
| 1 | `bc_material` 无价格字段，成本金额的单价由调用方传入 | W7（合同结算） | 缺价按 0 计并 WARN；需要物料价格主数据或合同清单价 |
| 2 | 对账 Job 不覆盖"成本 vs 库存"（无 D4 维度） | W7 | 需要流水带金额或成本表带来源流水号，涉及加列（R-4） |
| 3 | `bc_stock_log` 分片后本条链路形状需重评 | W6-P2 ✅ **已复核**：跨服务全局回滚不受影响——`SeataOutboundServiceImpl` 刻意只对 `bc_material_stock` + `bc_project_cost` 建全局事务，流水仍写主库单表（`design-sharding.md` §6.3）；若将来流水改走分片数据源，**每个分片库各需一张 undo_log**，且跨库成本上升，届时按本节口径重评 |
| 4 | TC 生产级高可用（db 存储 + 集群 + 监控） | W8（部署上线） | 当前本地 file 模式仅供开发 |
| 5 | 出库链路的压测（全局锁瓶颈量化） | W6 Phase 5 | 若要高并发需降级为 MQ 异步（§5.3） |
| 6 | 跨服务全局回滚的**自动化**集成测试（`@SpringBootTest`） | W7 或 W6 后续轮次 | 当前被基座 `mvcResourceUrlProvider` 循环依赖挡住，见 §7.3 末；现用"起真服务 + HTTP + 原生 mysql 旁观"的人工流程代替（可重复执行的命令已固化在本节） |
| 7 | `SeataDemoController` 的 Security 白名单要**手动**打开 | 联调/演示时 | 默认注释在 `SecurityConfiguration` 里，这是刻意的第二道闸（见该类注释）；打开即"任意扣库存无鉴权"，禁止在生产打开 |
