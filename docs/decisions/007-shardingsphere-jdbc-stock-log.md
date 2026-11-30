# ADR-007: 引入 ShardingSphere-JDBC 5.5.3，但**不让它接管主数据源**

- 日期：2026-11-30
- 状态：接受
- 关联：AGENTS R-2 / R-4 / §6.4（依赖保守）；spec v1.2 §6.3（分库分表）、D18（单机多 schema 模拟）；`docs/plans/plan-w6-consistency-report.md` Phase 2；`docs/architecture/design-sharding.md`
- 补充经验：lessons L3-19（H2 `MODE=MySQL` 大小写）、L3-21（`floorMod` 分片归属与直觉相反）、L3-16（集成测试静默跳过）、L1-1f（依赖仲裁要验到底）、**新增 L2-22**（ANTLR 运行时被传递依赖降级）

## 背景

spec §6.3 要求对 `bc_stock_log` 落地分库分表：**逻辑 4 库 × 每库 8 表 = 32 片**，分片键 `project_id`，受 16G 本机资源约束（D18）以**单机 MySQL 多 schema**（`pm_log_0..3`）模拟。

动手前按 AGENTS §6.3「不猜接口 / 依赖保守」先查基座，结论是**基座完全没有 ShardingSphere**：

| 检查项 | 命令 | 结果 |
| --- | --- | --- |
| `yudao-dependencies` 是否托管版本 | `Select-String -Path yudao-dependencies/pom.xml -Pattern sharding` | **0 命中** |
| 全仓 pom 是否已有坐标 | 对全部 `pom.xml` grep `shardingsphere` | **0 命中** |
| 本地仓库是否已下载 | `ali_repo\org\apache\shardingsphere` | **不存在**（首次引入） |
| 前置资产 | `docker/mysql/init/01-create-databases.sql` | 已建 `pm_log_0..3` 四个空 schema（D18 预留） |

所以这是**新引入一个重量级框架依赖**（AGENTS R-4 要求记 ADR），并且必须回答一个 spec 没规定、但决定整个方案形态的问题：**接入方式**。

## 决策

### 1. 坐标与版本：`org.apache.shardingsphere:shardingsphere-jdbc:5.5.3`，由本项目 BOM 托管

**不要只看 `shardingsphere-jdbc` 一个坐标**。读 5.5.3 的 pom 得到实证结论：

| 需要的坐标 | 5.5.3 里在 `shardingsphere-jdbc` 中的作用域 | 缺了会怎样 |
| --- | --- | --- |
| `shardingsphere-sharding-core` | **test**（不传递） | 编译期找不到 `ShardingRuleConfiguration` / `StandardShardingAlgorithm` |
| `shardingsphere-infra-data-source-pool-hikari` | **test**（不传递） | 运行期找不到连接池 SPI |
| `shardingsphere-standalone-mode-repository-memory` | 不传递 | 启动即报"找不到 mode repository" |
| `shardingsphere-authority-simple` | 不传递 | 鉴权阶段 NPE |
| `shardingsphere-infra-algorithm-key-generator-snowflake` / `-uuid` | 不传递 | 算法注册表初始化报 `UnregisteredAlgorithm` |
| `shardingsphere-jdbc-dialect-mysql` | （聚合包装） | MySQL 方言缺失 |

所以本模块显式声明 **8 个坐标**（同一版本 5.5.3，不是 8 个框架）。

### 2. 引入 ANTLR 运行时仲裁：`antlr4-runtime` → **4.13.2**

**这是本次引入踩到的最大坑，必须留在 ADR 里**（新增 lessons L2-22）。

```
现象：ShardingSphere 解析第一条 MySQL SQL 即抛
  UnsupportedOperationException: java.io.InvalidClassException:
    org.antlr.v4.runtime.atn.ATN; Could not deserialize ATN with version 4 (expected 3)
根因（dependency:tree 实证）：
  seata-spring-boot-starter 2.6.0
    └─ seata-all 2.6.0
         └─ seata-sqlparser-antlr
              └─ org.antlr:antlr4:4.8   ← 把 antlr4-runtime 钉在 4.8
  而 shardingsphere-parser-sql-engine-mysql 的语法生成物按 ATN 序列化版本 **4** 产出。
实测常量：antlr4-runtime 4.9.3 → SERIALIZED_VERSION=3；4.10.1 / 4.13.1 / 4.13.2 → =4
```

- 选 **4.13.2** 而不是 4.10.1：`parser-mysql` 是 4.13.2 工具链生成的，用 4.10.1 虽能跑，但运行期持续打印
  `ANTLR Tool version 4.13.2 ... does not match the current runtime version 4.10.1`（版本错配隐患）；
- **风险与回归要求**：Seata 的 SQL 解析位于**未启用**的 undo 脏写检测路径（`client.undo.data-validation` /
  `sql-parser-type` 默认关），本项目只用 undo_log 的读写。因此从 W6-P2 起，
  **「Seata AT 全链路单测 + 分片单测」必须同批跑绿**；将来若开启 undo 数据校验，需重新回归本仲裁。

### 3. **不让 ShardingSphere 接管 `spring.datasource`**（本 ADR 的核心决策）

教科书做法是把 `spring.datasource.url` 换成 `jdbc:shardingsphere:...`。**本项目不这么做**，原因是基座的
`spring.datasource.dynamic`（Dynamic Datasource 4.6 + Druid + Seata AT）同时承载：

| 被掀掉的能力 | 后果 |
| --- | --- |
| Seata `DataSourceProxy`（AT 分支注册） | 回滚时 material 侧已扣库存不补偿——**W6-P1 的成果直接失效** |
| Druid 监控 / 慢 SQL | SQL 画像消失 |
| `@DS(slave)` | 读写分离入口消失 |
| 多租户插件的连接获取路径 | 租户隔离需重新验证 |
| 单测 H2 装配 | 数十个既有单测要改装配方式 |

**本项目的接法**：另建一个**独立**的 `ShardingSphereDataSource`（Bean 名 `stockLogShardingDataSource`），
其 4 个逻辑数据源指向同一 MySQL 的 `pm_log_0..3`；只被 `StockLogShardingRepository`（路由计算）
与 `StockLogShardingController`（运维只读探测）使用。业务写流水仍走主数据源的事务连接，
把 `StockLogShardingRule` 算出的**物理表名**拼进 SQL —— 这样「库存行 + 流水行」仍在**同一个本地事务**里同成败。

### 4. 分片算法：自定义 STANDARD（库/表两个实例），而非内置 `MOD` / `INLINE`

- 5.5 的内置 `MOD` / `INLINE` 在**分片键缺失时会广播全部 32 片**（实测有 `Actual SQL` 为证）；
- spec §6.3 允许「限制必须带项目条件」，本项目选**拒绝**，因此需要自定义算法在
  `doSharding(available, shardingValue)` 里对「无分片键」直接抛 `StockLogShardingException`；
- 另有工程收益：公式显式写在 `StockLogShardingRule`（纯函数）里，可以被单测逐条验证
  「两段算法 ≡ `project_id % 32`」，并且与迁移脚本的 `WHERE` 条件逐字对应（归属校验才可执行）。

### 5. 主键由**应用侧**雪花生成（MyBatis-Plus `ASSIGN_ID`），不用 ShardingSphere 的 `SNOWFLAKE` keyGenerator

ShardingSphere 的 keyGenerator 会把主键生成下沉到中间件，而业务代码在写库前就已经在日志/响应里用了
`StockLogDO#getId()`；两处生成会出现「日志里的 id ≠ 库里的 id」。因此关闭 keyGenerator，由
`id-type: ASSIGN_ID` 在应用侧生成。

## 被否方案

| 方案 | 否掉的理由 |
| --- | --- |
| 用 `spring.datasource` 接管（教科书接法） | 掀掉 Seata/Druid/@DS/多租户/单测装配，风险面覆盖整个服务 |
| 用 ShardingSphere 内置 `MOD` 分片 | 缺分片键时广播 32 片且**不报错**，无法落地 spec §6.3 的"必须带项目条件" |
| 用 `INLINE`（5.x 旧风格，`$->{...}` 一次返回 `库_表`） | 5.5 的 STANDARD 算法签名按单层返回；且 INLINE 同样会广播 |
| 4 库拆成 4 个独立 MySQL 实例 | 本机 16G 内存 + Docker Desktop 跑不动（D18 已定：单机多 schema 模拟） |
| 引入 ShardingSphere-Proxy（独立进程） | 多一个需要部署/运维持有的组件；本项目的分片对象只有 1 张表，收益不抵成本 |
| 手写分片（DAO 层按公式拼表名，不引框架） | 等于重新实现 ShardingSphere 的规则/校验；且 ADR 评审时无法对标业界标准实现 |

## 影响面

- **代码**：material 模块新增 `framework/sharding/`（6 个类）+ 1 个运维只读 Controller；
  `StockServiceImpl#getStockLogPage` 增加强制分片键校验（错误码 `1-102-120-000`）；
  既有写流水路径（`StockServiceImpl` / `RequisitionV1SubmitHandler` / `RequisitionDeductTransaction` /
  `StockRollbackService` / `StockReconcileService` / `SeataOutboundServiceImpl`）**无需改动**
  （它们本来就以 `project_id` 为首参）。
- **依赖**：material-server +9 个坐标（同一版本 ShardingSphere 8 个 + antlr4-runtime 1 个），
  `yudao-dependencies` 新增 2 个版本属性 + 9 条 `dependencyManagement`。
- **配置**：`application.yaml` 加分片开关段；`application-local.yaml`（模板，未跟踪）加 4 组数据源。
- **DDL/脚本**：`sql/buildcloud/13-stock-log-sharding.sql`（32 张表）、`14-stock-log-migrate.sql`（迁移+校验+回滚）。
- **单测**：新增 20 例（规则 12 / H2 真路由 6 / 真 MySQL 2）；改动既有用例 1 例
  （`StockServiceImplTest#testGetStockLogPage_projectIdRequiredForShardRouting`：W4 留下的「锁住旧行为」用例
  在 W6 有意反转，用例注释原话就是"将来若改为强制校验，会在此处暴露"）。
- **运维**：新增只读接口 `/admin-api/buildcloud-material/stock/sharding/{route,topology}`（权限 `material:stock:reconcile`）；
  新增降级开关 `buildcloud.material.sharding.enabled`（false = 回到单表，不发版即可回滚）。

## 验证

| 项 | 命令/方式 | 结果 |
| --- | --- | --- |
| 编译 | `mvn -pl buildcloud-module-material/...-server install -Dmaven.test.skip=true` | BUILD SUCCESS |
| 路由算法 | `StockLogShardingRuleTest`（12 例） | 全绿 |
| **真路由**（H2） | `StockLogShardingRoutingIntegrationTest`（6 例） | 全绿，`Actual SQL` 逐条核对 |
| **真 MySQL 路由** | `StockLogShardingMySqlIntegrationTest`（2 例） | 全绿 |
| 迁移脚本 | 对 `bc-mysql` 真跑 124 行存量 | 行数/数量/归属三项全绿 |
| 分布均匀 | 1000 条按公式造数 | 31~32 行/片，偏差 ±2.4% |

细节与原始输出见 `docs/architecture/design-sharding.md` 第 8 节与附录 A。
