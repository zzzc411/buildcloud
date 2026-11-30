# 分库分表设计：`bc_stock_log`（4 库 × 8 表 = 32 片）

> 状态：v1.0（W6-P2 产出）
> 依据：spec v1.2 §6.3 全文、D18（单机多 schema 模拟）、§7.1（核心表清单）
> 关联：`sql/buildcloud/13-stock-log-sharding.sql`（建表）、`sql/buildcloud/14-stock-log-migrate.sql`（迁移与回滚）、`docs/decisions/007-shardingsphere-jdbc-stock-log.md`（ADR）
> 代码：`com.buildcloud.material.framework.sharding.*`
> 数字口径：本文所有容量/性能数字均为**本地实测**，原始输出见文末「附录 A」；对外引用须遵守 AGENTS R-6（只能引自 `docs/testing/` 报告）

---

## 1. 为什么要分这张表（背景）

`bc_stock_log` 是材料域唯一「只增不改、按业务发生顺序排列」的表：

| 特征 | 数值/事实 | 后果 |
| --- | --- | --- |
| 增长速率 | 一次申领 N 行明细 → N 条扣减流水；一次入库 1 条；一次冲正 1 条 | 随业务线性增长，**不回缩** |
| 写入模式 | 只 INSERT（更正靠"冲正流水"，不 UPDATE 历史） | 写热点集中在表尾 |
| 查询模式 | 「某项目某时间段的流水」占绝大多数 | 天然带 `project_id` |
| 生命周期 | 归档按项目/年度剪切 | 单表会变成"必须归档才能动"的巨石 |

spec §6.3 的判定是：**这是全库增长最快、压测会灌到百万级的表**，因此选它作为分库分表的对象——其余 6 张材料域表（目录/物料/供应商/库存/申领单/明细）都是"行数受业务主数据规模约束"的表，分片的收益远小于复杂度成本。

**结论**：只分 `bc_stock_log`，其余表保持单库单表。这决定了后面所有设计的一个前提——**分片是一个"局部事实"，不是整个服务的事实**。

---

## 2. 分片键为什么是 `project_id`

分片键的选择只有一条硬标准：**能覆盖 90% 以上的查询，且写入时一定拿得到**。`project_id` 三条全中：

### 2.1 业务查询天然带它

库存流水不是"某物料的历史"，而是"某项目用了多少料"：

- 管理端「库存流水」页面：先选项目，再看该项目的时间段流水；
- 对账 Job：按 `(project_id, material_id)` 维度校验 `Σquantity == available_qty`；
- V2 幂等消费：按 `(project_id, material_id, biz_no, biz_type)` 判重；
- 迁移/归档：按项目整体剪切。

我在代码里逐条核对过 `StockLogMapper` 的 10 个方法，**全部以 `project_id` 作为首个参数**（这是 W4/W5 就已形成的口径，不是为分片新加的）。分片后这些 SQL 不需要改写就能路由到单片。

### 2.2 数据权限也是按项目

`docs/spec` §5.1 的数据权限模型是「项目成员只能看本项目数据」。分片键与权限维度重合，意味着**越权查询在物理上就查不到别人的数据**——这是分片键选对之后白拿的一层防御（`pm_log_1` 里根本没有 `project_id` 属于 `pm_log_0` 的行，见附录 A 的 `3.4 归属错位 = 0`）。

### 2.3 写入链路一定拿得到

所有产生流水的入口（入库、申领扣减、退回、冲正、对账补正）都由"某个项目的某张单"触发，`project_id` 在方法签名里就是必传参数。**不存在"写的时候不知道分片键"的场景**，所以不需要"基因法/全局索引表"这类补丁。

### 2.4 为什么不选另外两个候选

| 候选分片键 | 为什么不选 |
| --- | --- |
| `id`（雪花） | 雪花是时间有序的，按 id 分片 = 按时间分片 → **新数据全部打进同一个分片**（写热点集中，分片失去意义）；且几乎没有任何业务查询是"按流水 id 区间" |
| `material_id` | 物料是**跨项目共享的主数据**（HRB400 钢筋在 30 个项目都用），按物料分片会让"查某项目流水"变成广播全部分片——正好把最高频的查询打垮 |
| `tenant_id` | 本项目是单租户部署（`tenant_id` 全为 0/1），分片后等于只有 1 片在用 |
| `create_time`（按月） | 时间分片适合"归档/冷热分离"，但会让热分片（当月）承担全部写入；且跨月查询要归并，与"按项目看流水"的形态不符 |
| `(project_id, material_id)` 复合 | 分片算法对复合键的取模语义不直观，且 `material_id` 不是所有查询都带（按项目看全部流水时不带），复合键会让一半查询失去路由能力 |

### 2.5 选错的代价（面试点）

分片键选错是**不可逆**的设计错误——数据写进去之后，换分片键 = 全量重分布 + 双写 + 停写窗口。它在生产上的表现通常是"分片上线后 P99 反而变差"，因为：

1. 高频查询不带分片键 → 每次广播 N 片 → 原本单表单索引的一次扫描，变成 N 次扫描 + 归并排序；
2. 写入热点集中 → 某个分片先撞上磁盘/连接数上限，其余分片还空着；
3. 跨片事务 → 需要引入分布式事务（本项目因此把"跨片"直接判为禁止，见第 4 节）。

**判断方法**：拿到业务 SQL 清单，按 `WHERE` 列做频次统计，选"每个查询都带、且写入必然有值"的那一列。本项目这份统计的结论就是 `project_id`。

---

## 3. 32 片是怎么算出来的

### 3.1 拓扑

```
逻辑表 bc_stock_log
  → 4 个逻辑库  pm_log_0 .. pm_log_3      （D18：单机 MySQL 多 schema 模拟）
    × 每库 8 张表 bc_stock_log_0 .. _7
  = 32 个物理分片
```

### 3.2 路由公式（与 `StockLogShardingRule` 逐字对应）

```
库序号 = floorMod(project_id, 4)                 → pm_log_{库序号}
表序号 = floorMod(project_id / 4, 8)             → bc_stock_log_{表序号}      （/ 是整除）
```

**为什么这不是"两段随意哈希"，而是取模 32 的等价形式**：

```
project_id % 32 = (project_id % 4) + 4 × ((project_id / 4) % 8)
```

因为 `32 = 4 × 8` 且 `4 | 32`。也就是「先对 32 取模，再把 32 个桶按 4 个一段切成库、段内偏移切成表」。
这一点在单测 `testShardIndexEquivalentToMod32` 里对 `project_id ∈ [0, 999]` **逐条比对验证**过，不是推导完就完事。

期望值示例（单测与集成测试都用这三条，注释里写算式）：

| project_id | 库序号 | 表序号 | 物理分片 |
| --- | --- | --- | --- |
| 1 | `floorMod(1,4) = 1` | `floorMod(1/4,8) = 0` | `pm_log_1.bc_stock_log_0` |
| 4 | `floorMod(4,4) = 0` | `floorMod(4/4,8) = 1` | `pm_log_0.bc_stock_log_1` |
| 0 | `0` | `0` | `pm_log_0.bc_stock_log_0` |
| 31 | `floorMod(31,4) = 3` | `floorMod(31/4,8) = 7` | `pm_log_3.bc_stock_log_7` |

> **L3-21 的坑**：`floorMod(1, 4) == 1`，所以 `project_id = 1` 落在 **1 号库**而不是 0 号库。直觉上"第一个项目应该在第一个分片"，实际不是。所有测试的期望值都从公式算出来，不手推。

**为什么先按 4 切库、再按 8 切表，而不是「先切 8 张表再切 4 个库」**：
相邻的 `project_id`（1,2,3,4…）会依次落到不同的库。如果反过来（表序号取 `% 8`），`project_id = 1..8` 会全部进 `pm_log_0` 的 8 张表——**新建一批项目时，4 个库只有一个在写**，那就是热点库。当前的写法让写入压力在 4 个库之间天然轮转。

### 3.3 为什么是 4 × 8 = 32，而不是 8 库 × 8 表或 2 库 × 16 表

| 方案 | 分片数 | 评价 |
| --- | --- | --- |
| 2 库 × 8 表 = 16 | 16 | 单库压力减半，但 `pm_log` 库的连接池与 buffer pool 仍承担一半写入；扩容时要从 2 库拆到 4 库，跨库迁移面大 |
| **4 库 × 8 表 = 32** | **32** | **本方案**：本地 4 个 schema 落在同一 MySQL 实例（D18），真实部署时是 4 个实例；32 片的粒度足以让百万级流水每片 3 万行左右，索引仍能整棵驻留内存 |
| 8 库 × 8 表 = 64 | 64 | 本机 16G 内存 + Docker Desktop 跑不动 8 个 MySQL 实例（见 `docs/ops/middleware-limits.md`）；且 `project_id % 64` 在项目数只有几千时，每片数据量太小、连接开销占比上升 |
| 4 库 × 32 表 = 128 | 128 | 表太多，`information_schema` 膨胀、DDL 变更 32 倍工作量，收益递减 |

**32 的另一个务实理由**：`32 = 2^5`，取模退化成位运算；而且它同时是「4 个 Xxl-Job 分片广播」与「8 的倍数」的公约数，对账 Job 的 `projectId % 32` 分片与这里的分片粒度**可以直接对齐**（W5 的分片广播用的是 `floorMod(projectId, shardTotal)`，口径一致）。

### 3.4 为什么分片后不能用自增 ID（面试点）

**这是分片最容易被忽略、也最容易上线即炸的一条。**

- 32 张表各有自己的 `AUTO_INCREMENT`，都从 1 开始 → `pm_log_0.bc_stock_log_0` 的 `id=1` 与 `pm_log_1.bc_stock_log_1` 的 `id=1` 是**两个不同实体**；
- 主键不再全局唯一 → 按 id 删除/更新（本项目对账补偿的 `deleteById`）会**改到别人的数据**；
- 分页排序 `ORDER BY create_time DESC, id DESC` 在跨片归并时失去稳定序（同毫秒内无法用 id 定序）；
- 更隐蔽的问题：任何"用 id 反查归属分片"的代码都失效了（自增 id 不含分片信息）。

**本项目的解法**：主键改用**雪花算法**（MyBatis-Plus `ASSIGN_ID`，在**应用侧**生成，不是数据库生成）：
- 全局唯一（workerId + 时间戳 + 序列）；
- 64 位 `long`，高位是时间戳 → 趋势递增，B+ 树顺序写、不页分裂（这点比 UUID 好得多，UUIDv4 的无序性会让索引页分裂率显著上升）；
- 不依赖任何中心化组件（对比"Redis INCR 发号"：多一个可用性依赖；"数据库号段"：多一次 DB 往返 + 号段用尽时的尖刺）。

**本项目的具体做法**：`id` 列在分片表里是 `bigint NOT NULL`（**无** `AUTO_INCREMENT`、**无**默认值），由 `StockLogDO` 的 `@TableId` + 模块级 `id-type: ASSIGN_ID` 在插入前填好。少写 id 会立刻报 1364 而不是静默插 0。单测 `testSnowflakeIdGeneration` 验了 1000 个 id 不重复/为正/趋势递增，`testSnowflakeIdPersistedAsIs` 验了"应用侧生成值 == 库里落的值"（不回读）。

> 一个容易踩的坑：ShardingSphere 自带 `SNOWFLAKE` keyGenerator，但**本项目没用它**——它把主键生成下沉到中间件，而我们的业务代码在写库前就已经在日志/响应里用 `log.getId()` 了。两处生成会产生"日志里的 id 与库里的 id 不同"的诡异现象。

---

## 4. 跨片查询的取舍：为什么**拒绝**而不是聚合

### 4.1 事实：ShardingSphere 自己不会拒绝

必须先把事实钉住。我实测了 `SELECT COUNT(1) FROM bc_stock_log`（不带 `project_id`）在 ShardingSphere 5.5.3 下的行为：

```
Logic SQL:  SELECT COUNT(1) FROM bc_stock_log
Actual SQL: pm_log_0 ::: SELECT COUNT(1) FROM bc_stock_log_0 UNION ALL ... UNION ALL SELECT COUNT(1) FROM bc_stock_log_7
Actual SQL: pm_log_1 ::: （同上 8 片 UNION ALL）
Actual SQL: pm_log_2 ::: （同上 8 片 UNION ALL）
Actual SQL: pm_log_3 ::: （同上 8 片 UNION ALL）
→ 返回合并后的全量计数
```

也就是说：**它广播，而且"成功"返回**。这条行为被 `StockLogShardingRoutingIntegrationTest#testMissingShardingKeyIsBroadcastByShardingSphere` 锁定为回归用例——它不是在夸这个行为，而是**把"为什么守卫必须在应用侧"变成可执行的证据**。

### 4.2 spec 给的两条路

spec §6.3 原文：「全局查询走异步聚合（分片并行查 + 归并）**或**限制必须带项目条件」。

### 4.3 本项目选「限制必须带项目条件（拒绝）」

| 维度 | 广播聚合（允许无限定查询） | **拒绝（本方案）** |
| --- | --- | --- |
| 单次查询代价 | 32 次索引/全表扫 + 归并排序 + 32 个连接 | 1 次分片内查询 |
| 尾延迟 | 由**最慢的分片**决定（32 取 max，长尾被放大） | 可预测 |
| 失败面 | 任一分片超时/抖动 → 整条查询失败 | 单片，影响面 1/32 |
| 连接池 | 单请求可能占满 4 个库的连接池 | 1 个连接 |
| 深分页 | `LIMIT 100000, 20` 要在 32 片各翻 100020 行 | 不允许出现（见下） |
| 代码正确性 | 无限定查询"看起来能跑"，缺陷被掩盖 | 缺键立刻报错，问题在开发期暴露 |

**决定性理由：深分页。** 允许广播之后，管理端一个"全部流水"页面翻到第 5000 页，就是 32 片各翻 10 万行再归并——这不是"慢一点"，是把库打穿。而这类页面**恰恰是产品会提的需求**。与其等它上线后靠肉眼评审 SQL 拦截，不如让分片层缺失条件时**根本不返回结果**。

### 4.4 落地：三道守卫（都不是"提醒"，是"拒绝"）

| 层 | 位置 | 行为 |
| --- | --- | --- |
| 接口/Service | `StockServiceImpl#getStockLogPage` | `projectId == null` → 抛业务错误码 **`1-102-120-000 STOCK_LOG_SHARDING_KEY_REQUIRED`**（用户可纠正：补个项目条件） |
| 分片算法 | `StockLogShardingAlgorithm#doSharding` | 分片值缺失/为空 → 抛 `StockLogShardingException`（编程错误，不是业务错误） |
| 数据契约 | `StockLogMapper` 的 10 个方法 | 每个方法首个参数都是 `projectId`（W4/W5 已形成，非分片新增） |

**为什么错误码和异常分成两类**：前者是**用户可纠正**的输入问题（前端补个项目选择器就好）；后者是**程序员写错 SQL**，必须让它在开发期炸而不是变成线上慢查询。混用会让运维把 `1-102-120-000` 当业务提示忽略掉。

### 4.5 真的有"全局视图"的需求怎么办（不假装没有）

有，而且合理：**报表/汇总**要看"全公司材料消耗"。本项目的答案是**不与分片在查询时对抗，而是在写入时预聚合**：

- 报表域自己的汇总表（W6-P3 产出）在**写入/定时任务**时按项目累加；
- 报表任务按 `project_id` 分片（`floorMod(projectId, shardTotal) == shardIndex`），**每条子查询都带分片键**，即使将来切到分片数据源也只会路由到单片；
- 报表导出走**异步 + 流式写**（EasyExcel），不要求"一条 SQL 查出百万行"。

这就是 spec 里「异步聚合」的真实含义：**不是"查询时让 32 片并行算"，而是"把聚合前移到写入侧，查询时只查单片"**。查询时并行聚合只在"一次性运维分析"时才有价值，那种场景更适合直连从库或 OLAP，而不是让业务库承担。
### 4.6 与 report 域的边界（两套"分片"是不同维度，不要混淆）

W6-P3（`buildcloud-module-report`）也在 Xxl-Job 里用了 `shardIndex / shardTotal`。这两个"分片"**完全不同维度**，混用会得出错误结论：

| | 本设计的存储分片 | report 域的调度分片 |
| --- | --- | --- |
| 维度 | **存储**：一条流水落在哪个库/表 | **调度**：哪个执行器实例跑这次导出 |
| 计算 | `floorMod(project_id, 4)` / `floorMod(project_id / 4, 8)` | `XxlJobHelper.getShardIndex()`（执行器编号，与数据无关）|
| 用途 | SQL 改写、路由 | 任务抢锁、断点跳过、日志 |
| 数据过滤 | **决定**读到哪些行 | **不做任何行过滤** |

**所以两者不需要"对齐"**。report 侧当前把 `project_id`（= `bc_project.id`，无二次映射）原值下推到 SQL，剩下交给 ShardingSphere 路由；它能路由到单片的前提**只有一条**：下推的 `project_id` 与 `bc_project.id` 同源。**report 的 `shardIndex` 与库号错位不会导致数据错**，因为前者不参与行过滤。

**当前 report 读 `bc_stock_log` 走的是主库单表**（普通 `@Mapper` + 基座 dynamic-datasource primary），不经过本文的分片数据源；因此 32 张分片表的数据分布对报表**零影响**。若将来切到分片数据源，只要每次查询都带 `project_id`（报表已如此），就只会命中单片——这正是第 4 节"拒绝无键查询"这条约束能长期成立的价值所在。

> 交叉引用口径由 report worker（w6p3-report）核对代码后确认：`ReportExportExecutor` 全类**没有** `floorMod(projectId, shardTotal)` 这类过滤，`shardIndex` 仅用于断点与日志。

---

## 5. 迁移方案：四步 + 回滚预案

完整可执行 SQL 见 `sql/buildcloud/14-stock-log-migrate.sql`（含预检、32 条迁移语句、5 项校验、切读清单、回滚与反向补齐）。这里只讲设计取舍。

### 5.1 四步

| 步骤 | 做什么 | 判据（可执行） |
| --- | --- | --- |
| **① 停写** | 冻结写入口（本地停服务 / 生产摘网关权重）；**同时确认 MQ 在途消息为 0** | RocketMQ 消费组堆积 = 0 |
| **② 迁移** | 32 条 `INSERT ... SELECT`，按 `project_id % 4` / `(project_id DIV 4) % 8` 分批；全部带 `NOT EXISTS` 保证幂等 | 每片 `affected rows` 之和 == 源表行数 |
| **③ 校验** | 行数 / `SUM(quantity)` / 分布 / **逐片归属** / 抽样逐字段 | 全部满足才允许切读，见 5.3 |
| **④ 切读 + 停旧写** | 打开 `sharding.enabled=true` → 核对 topology 接口 → 观察期 | `topology` 返回 32/32 且行数一致；单表 `create_time > 切读时刻` 的行数 = 0 |

### 5.2 为什么是"停写"而不是"双写"

spec 给的是「双写 → 迁移 → 校验 → 切读 → 停旧写」。本项目在**当前数据量（万级）**上选"短停写"，理由：

| 维度 | 双写 | **停写（本方案）** |
| --- | --- | --- |
| 代码改动 | 应用侧同时写两处 + 影子对账逻辑 | 0 行代码（迁移是纯 SQL） |
| 一致性风险 | 两处写入顺序/失败语义要设计（一处成功一处失败怎么办） | 无并发写，天然一致 |
| 停机窗口 | 0 | 分钟级（万级数据 INSERT SELECT 是秒级） |
| 适用规模 | 千万级以上、不能停机 | 十万级以下 |

**这个选择是有边界的，必须写清楚**：流水到千万级时，停写窗口会变成小时级，那时应当改成双写 + 影子对账。本项目 W8 的压测如果灌到百万级，迁移策略需要重新评估——这不是"以后再说"，是与 spec §6.3 的偏差项，记在这里。

### 5.3 校验的五项，以及为什么"归属校验"最关键

| # | 校验 | 抓什么缺陷 |
| --- | --- | --- |
| 3.1 | 源表行数 == 32 片行数之和 | 漏迁/重迁 |
| 3.2 | `SUM(quantity)` / `SUM(balance_after)` 两侧相等 | 丢列/精度截断/错值 |
| 3.3 | 每片偏差 < 10% | 路由倾斜（**只对均匀造数是硬指标**，真实存量天然不均，见下） |
| **3.4** | **每片内不存在 `project_id % 4 <> 库号` 或 `(project_id DIV 4) % 8 <> 表号` 的行** | **分片算法与迁移脚本不一致（唯一可执行判据）** |
| 3.5 | 抽样 20 条逐字段比对 | 列错位 |

**3.3 的陷阱**要单独说：真实存量的分布**天然不均匀**（5 个项目就只有 5 个分片有数据）。把 3.3 当硬指标去卡真实迁移，会让一个完全正确的迁移报 27 个 WARN。**真实存量的硬指标是 3.1 + 3.4**；3.3 的 10% 只适用于"造数脚本灌的均匀数据"（附录 A 的 1000 条造数实测：31~32 行/片，偏差 ±2.4%）。

### 5.4 回滚预案（两种情形）

**情形 A：切读前发现问题** → 无需回滚。单表始终是唯一被写的一方，数据完好；清空分片（或直接重跑，靠 `NOT EXISTS` 自愈）后重来。

**情形 B：切读后发现严重问题** →
1. **T+0 止血**：`sharding.enabled=false` + 重启（**一个配置项，不发版**）。读立刻回到单表。
2. **T+1 反向补齐**（关键，也是最容易漏的一步）：切读期间写进分片的新流水**不会**自动回到单表。若只做 T+0 不做 T+1，对账 Job 会把差额报成 D1/D2 差异并"修复"——**把数据改得更乱**。反向补齐 SQL 与迁移完全对称（`分片 → 单表`，`NOT EXISTS` 幂等）。
3. **T+1 校验**：单表行数 == 32 片行数之和、`SUM` 相等。
4. **T+2 清分片**：`TRUNCATE` 32 张表（保留结构）。

**为什么不切完就删单表**：
- 最常见的故障是"某个后台 Job/报表还在读单表"——删表会让它**静默返回空**，比报错危险得多；
- 反向补齐必须以单表为目标，单表没了只能靠备份恢复；
- 30 天存档成本 ≈ 几百 MB，远低于一次数据事故。

**归档做法**：先 `RENAME TABLE`（毫秒级元数据操作、不影响在读连接）改名 `bc_stock_log_archive_YYYYMMDD`，再等一个完整对账周期才 `DROP`。

### 5.5 降级开关（plan-w6 风险表的落地）

`buildcloud.material.sharding.enabled=false` → `StockLogShardingDataSourceConfiguration` 整个不装配，业务代码回到 MyBatis-Plus 直连单表。**这意味着"分片功能"在架构上是一个可插拔的横切模块，不是把整个服务改造成分片服务**——这是第 6 节"为什么不接管主数据源"带来的直接收益。

---

## 6. 架构取舍：为什么没让 ShardingSphere 接管主数据源（ADR-007）

这是本项目与"教科书式 ShardingSphere 接法"的**最大差异**，必须讲清楚。

### 6.1 教科书接法

```yaml
spring:
  datasource:
    driver-class-name: org.apache.shardingsphere.driver.ShardingSphereDriver
    url: jdbc:shardingsphere:classpath:sharding.yaml
```

一步到位：所有表都过 ShardingSphere，SQL 自动改写。

### 6.2 本项目为什么没这么做

基座的 `spring.datasource.dynamic`（Dynamic Datasource 4.6 + Druid + **Seata AT**）同时承担：其余 6 张业务表、多租户插件、`@DS` 读写分离、`undo_log` 分支注册、单测 H2 装配。把 `spring.datasource` 换成 sharding-jdbc 驱动会**一次性掀掉**：

| 能力 | 掀掉之后 |
| --- | --- |
| Seata `DataSourceProxy` | AT 分支不注册 → 回滚时 material 侧已扣的库存不补偿（**W6-P1 的成果直接失效**） |
| Druid 监控与慢 SQL | 运维看不到 SQL 画像 |
| `@DS(slave)` | 读写分离入口消失 |
| 单测 H2 装配 | 几十个既有单测要改装配方式 |
| 多租户插件的连接获取路径 | 租户隔离需要重新验一遍 |

### 6.3 本项目的做法：**分片只覆盖一张表**

```
主数据源（Dynamic Datasource，不动）
  └── ruoyi-vue-pro.bc_stock_log + 其余 6 张表 + undo_log   ← Seata/多租户/Druid 全保留

分片数据源（独立，StockLogShardingDataSourceConfiguration）
  └── ShardingSphereDataSource
        ├── pm_log_0（HikariCP → jdbc:mysql://...:13306/，schema 由 SQL 改写指定）
        ├── pm_log_1
        ├── pm_log_2
        └── pm_log_3
        └── 规则：bc_stock_log → 32 片，STANDARD 分片（db/table 两个算法实例）
```

- 分片数据源**只被** `StockLogShardingRepository`（路由计算）与 `StockLogShardingController`（运维只读探测）使用；
- 业务写流水的 SQL 仍走主数据源的事务连接——**用 `StockLogShardingRule` 算出的物理表名拼进 SQL**，从而保证"库存行 + 流水行"在同一个本地事务里同成败（V1 行锁链路、W5 补偿链路都依赖这一点）。

### 6.4 这个取舍的代价（诚实记录）

| 代价 | 说明 | 缓解 |
| --- | --- | --- |
| 分片路由对业务代码**部分可见** | 写流水的地方要拿到分片后的表名 | `StockLogShardingRepository#routeQualifiedTable(projectId)` 一处封装；表名来自规则类，不是散落的字符串 |
| 不支持任意 SQL 自动改写 | 多表 JOIN、子查询、`UNION` 中的 `bc_stock_log` 不会被自动路由 | 本表的访问形态是单片等值读写 + 聚合，不存在这类 SQL；新增跨表 JOIN 需评审 |
| 跨片聚合要自己做 | 现成的广播归并被我们主动关掉了 | 本来就要拒绝（第 4 节），聚合前移到写入侧 |
| 需要额外维护 `pm_log_0..3` 的连接池 | 4 个 HikariCP × 10 连接 = 40 | 已计入 `middleware-limits.md` 的连接数预算 |

**结论**：如果本项目是一个"全新的、只做流水的服务"，接管主数据源是更省事的选择。但它是**在已有 Seata/多租户/Druid 存量架构上加一张表的分片**，局部方案的风险面小一个数量级。

---

## 7. 扩容怎么搞（面试点：取模 vs 一致性哈希）

### 7.1 取模的代价（本方案）

`project_id % 32` 在扩容到 64 片时，**几乎所有键的归属都会变**（只有 `project_id % 32 == project_id % 64` 的那一半不变，且库/表映射全变）。这意味着扩容 = **全量重分布**，就是第 5 节的四步流程再来一次。

为什么本项目仍然选取模：

| 方案 | 扩容代价 | 查询代价 | 适合场景 |
| --- | --- | --- | --- |
| **取模（本方案）** | 全量重分布（需停写/双写） | 路由是 O(1)，单片命中 | 分片数稳定、单次迁移可接受、按项目切分 |
| 一致性哈希 | 只迁移 `1/N` 的数据 | 路由要查哈希环（可缓存），且**范围查询完全失效** | 缓存节点、无范围查询的键值场景 |
| 预分片（提前按 1024 分，映射到物理库） | 扩容只改映射表，**不搬数据** | 多一次映射（内存） | **真的会长期扩容的业务** |
| Range 分片（按月/按 ID 区间） | 只搬边界分片 | 范围查询高效，热点集中在最新分片 | 时序数据 + 归档 |

**本项目为什么不用一致性哈希**：它把"键 → 分片"变成哈希环，好处是节点增减只影响相邻区间；但代价是**范围查询（`project_id BETWEEN` 这类）彻底没法路由**，而且路由不再是"算一下"而是"查一下"。对分片数固定的场景（4 库是 spec 定的，D18 受 16G 本机限制）没有收益。

**本项目的实际扩容路线（如果数据量继续涨）**：

1. **先纵向扩**：4 个 schema 从小实例迁到大实例（不改分片算法）；
2. **再"影子分片"**：保留 4 库 × 8 表，但对**最热的几个项目**做"单独小库"（按 `project_id` 白名单路由，算法加一层 override）；
3. **真要扩容到 64 片**：走四步迁移 + 反向补齐；此时若已有千万级流水，应改成**双写 + 影子对账**（第 5.2 节说的边界）；
4. **长期正解**：预分片——建 1024 张逻辑分片，物理上映射到 N 个库；扩容只改"逻辑分片 → 物理库"的映射表，不搬数据。本项目没做，因为它需要额外的映射层与"跨映射批量查询"的实现，收益要到 64 片以上才显现。

### 7.2 扩容必须同时考虑的"非分片"问题

扩容不只是搬数据：

- **雪花 ID 的 workerId**：32 片变 64 片后，如果部署多实例，workerId 分配要重新规划（本项目用 MyBatis-Plus 默认的"用 MAC/PID 推导"，多实例同机部署时需要显式配置 —— 这是 W8 部署上线时要补的一项）；
- **Xxl-Job 的分片广播数**：对账 Job 的 `shardTotal` 要与分片数对齐，否则会漏扫；
- **监控**：每个分片的行数/慢查询要能单独看（`/admin-api/buildcloud-material/stock/sharding/topology` 提供第一版）。

---

## 8. 验证与实测数据

| 验证项 | 方式 | 结果 |
| --- | --- | --- |
| 路由算法正确 | `StockLogShardingRuleTest`（12 例） | 全绿，含"两段算法 ≡ `% 32`"的 0..999 全量比对 |
| **真路由正确**（ShardingSphere 真实执行） | `StockLogShardingRoutingIntegrationTest`（6 例，H2） | 全绿：`Actual SQL` 显示 `pid=1 → pm_log_1 / bc_stock_log_0` |
| **真 MySQL 路由** | `StockLogShardingMySqlIntegrationTest`（2 例，`bc-mysql`） | 全绿：32 张表齐全 + `project_id NOT NULL` + 事务内写入回滚无残留 |
| 缺分片键被拒 | 单测 3 例 + 集成 1 例（锁定"ShardingSphere 会广播"这一事实） | 全绿 |
| 雪花 ID | 单测 2 例（1000 个不重复 + 落库值 == 应用侧值） | 全绿 |
| **迁移脚本**（真实 124 行存量） | 对 `bc-mysql` 执行 14 号脚本全流程 | 1.1~1.4 预检 OK；3.1 行数 124==124；3.2 `SUM(quantity)` 3426.5==3426.5；3.4 **32 片归属错位全为 0** |
| **分布均匀**（1000 条造数） | 按公式造数后逐片统计 | **31~32 行/片，均值 31.25，偏差 −0.8%~+2.4%（< 10%）**，归属错位 0 |

> 详细原始输出见附录 A。注意 `3.3 分布` 在**真实 124 行存量**上会报 27 个 WARN——因为只有 5 个项目（5 个分片有数据），这是**分布校验的固有限制**，不是迁移缺陷（见 5.3 的说明）。

---

## 9. 已知限制与后续

| # | 限制 | 影响 | 计划 |
| --- | --- | --- | --- |
| 1 | 跨片聚合被禁用 | "全公司材料消耗"类报表不能直接查 `bc_stock_log` | 由 report 域的汇总表承担（W6-P3），聚合前移到写入侧 |
| 2 | H2 下 ShardingSphere 需要"每片一个 database"才能识别 | 单测里用 4 个 H2 database 模拟 4 库；同 catalog 多 schema 会被识别成 0 张表 | 已写入集成测试类注释，避免后人再踩 |
| 3 | 停写式迁移只适合十万级以下 | 百万级迁移窗口不可接受 | 数据到千万级时改双写（5.2 的边界） |
| 4 | 未做"分片数变更"的在线扩容 | 扩容 = 全量重分布 | 见 7.1 的路线 |
| 5 | 分片数据源与主数据源的**连接数**要加总 | 4 × 10（分片）+ master/slave（主源） | 已计入 `docs/ops/middleware-limits.md` |

---

## 附录 A：实测原始输出

### A.1 ANTLR 版本冲突（依赖仲裁的依据）

```
现象：ShardingSphere 解析第一条 MySQL SQL 即抛
  UnsupportedOperationException: java.io.InvalidClassException: org.antlr.v4.runtime.atn.ATN;
  Could not deserialize ATN with version 4 (expected 3)
根因：seata 2.6.0 → seata-sqlparser-antlr → org.antlr:antlr4:4.8 → antlr4-runtime 4.8
      而 shardingsphere-parser-sql-engine-mysql 用 4.13.2 生成，要求 ATN 序列化版本 4
实测常量：antlr4-runtime 4.9.3 → SERIALIZED_VERSION=3；4.10.1 与 4.13.x → =4
处置：BOM 仲裁 antlr4-runtime=4.13.2（同时满足 Seata 与 ShardingSphere 两侧）
```

### A.2 迁移脚本在真实 124 行存量上的输出

```
| 1.1 源单表        | 1（存在） |
| 1.2 分片表总数    | 32 | OK |
| 1.3 存量          | total_rows=124, null_project_id=0, non_positive_project_id=0, distinct_projects=5 |
| 1.4 分片当前总行数 | 124（迁移后） |
| 3.1 行数对账      | source_rows=124, shard_rows=124 |
| 3.2 数量对账      | source_qty=3426.5000, shard_qty=3426.5000 |
| 3.4 归属错位      | 32 片全部为 0 |
| 3.5 抽样          | id=1→pm_log_1.bc_stock_log_0；id=3→pm_log_1.bc_stock_log_1（与公式一致） |
```

### A.3 1000 条造数的分布实测

```
| shard | row_count |
| TOTAL |      1000 |

| metric | min_rows | max_rows | avg_rows | shard_cnt |
| 偏差   |       31 |       32 |    31.25 |        32 |

| metric         | misplaced_total |
| 归属错位合计   |               0 |
```

偏差计算：`min 31 / 31.25 = -0.8%`，`max 32 / 31.25 = +2.4%`，**均远小于 10% 验收线**。

### A.4 真路由的 `Actual SQL`

```
INSERT INTO bc_stock_log (id, project_id, material_id, biz_type, quantity) VALUES (11, 1, ...)
  → Actual SQL: pm_log_1 ::: INSERT INTO bc_stock_log_0 (...)
INSERT ... VALUES (12, 4, ...)
  → Actual SQL: pm_log_0 ::: INSERT INTO bc_stock_log_1 (...)
INSERT ... VALUES (13, 0, ...)
  → Actual SQL: pm_log_0 ::: INSERT INTO bc_stock_log_0 (...)
INSERT ... VALUES (14, 31, ...)
  → Actual SQL: pm_log_3 ::: INSERT INTO bc_stock_log_7 (...)
```

---

## 附录 B：文件清单

| 文件 | 作用 |
| --- | --- |
| `sql/buildcloud/13-stock-log-sharding.sql` | 32 张分片表建表（幂等，显式 32 条 `CREATE TABLE IF NOT EXISTS`） |
| `sql/buildcloud/14-stock-log-migrate.sql` | 迁移四步 + 5 项校验 + 切读清单 + 回滚预案 + 反向补齐 |
| `framework/sharding/StockLogShardingRule.java` | 路由公式（纯函数，含 32 片常量与名字集合） |
| `framework/sharding/StockLogShardingAlgorithm.java` | ShardingSphere STANDARD 算法（库/表两实例，缺分片键拒绝） |
| `framework/sharding/StockLogShardingRepository.java` | 应用侧路由入口（`routeQualifiedTable` 等） |
| `framework/sharding/StockLogShardingDataSourceConfiguration.java` | 分片数据源装配（`@ConditionalOnProperty` 开关） |
| `framework/sharding/StockLogShardingProperties.java` | `buildcloud.material.sharding.*` 配置绑定 |
| `framework/sharding/StockLogShardingException.java` | 分片契约违规（编程错误） |
| `controller/admin/stock/StockLogShardingController.java` | 运维只读：`/route` 路由预览、`/topology` 拓扑与行数 |
| 测试 3 个类 | 规则 12 例 + H2 真路由 6 例 + 真 MySQL 2 例 |
