# ADR-006: 引入 Apache Seata 客户端（AT 模式），并在两个自研服务显式声明 starter

- 日期：2026-11-30
- 状态：接受
- 关联：AGENTS R-2 / R-4 / §6.4；spec v1.2 §6.4；`docs/plans/plan-w6-consistency-report.md` Phase 1；`docs/architecture/design-seata.md`
- 补充经验：lessons-learned L2-4（optional 依赖不传递）、L2-15（必须显式 EnableFeignClients）、L3-16（集成测试静默跳过）

## 背景

spec §6.4 要求落地 Seata AT：**审批通过回调链路 `buildcloud-material` 出库扣减 + `buildcloud-project` 项目成本归集更新（跨服务）**，并演示 undo_log 与回滚。

动手前按 AGENTS §6.3「不猜接口」先查基座有没有可复用的 Seata 集成，结论是 **基座默认不启用 Seata**：

| 检查项 | 命令 | 结果 |
| --- | --- | --- |
| `yudao-framework` 里有没有 Seata starter | 对 `yudao-framework/**` grep `seata`（pom/java/yaml） | **0 命中** |
| `yudao-dependencies` 是否托管 Seata 版本 | grep `seata` | **0 命中** |
| Spring Cloud Alibaba BOM 是否顺带托管 | `spring-cloud-alibaba.version = 2025.0.0.0` | **不托管 `org.apache.seata` 坐标**（只有 2.5.0 的旧 `io.seata` 在部分版本里出现过），本项目不依赖它 |
| 基座提供的材料 | `script/seata/`（README + dependencies.xml + seata.yaml + seatademo 源码 + demo SQL） | 存在，但**明确写着"不是 Maven 模块，不参与默认构建"**，是**可选接入材料** |

也就是说：**本项目要落地 spec §6.4，必须新引入一个框架依赖。** 这正是 AGENTS §6.4「不主动新增依赖；确需新增记 ADR」的适用情形，故立此 ADR。

同时 W6-P1 的前置条件已具备：`docker/middleware.yaml` 里已有 `seata-server`（`apache/seata-server:2.5.0.jdk17`，容器名 `bc-seata`，8091/7091），由 `02` 号计划（W1 中间件）就绪。

## 决策

### 1. 只用 `org.apache.seata:seata-spring-boot-starter`，版本 **2.6.0**，由本项目 BOM 托管

- 坐标：`org.apache.seata:seata-spring-boot-starter`（基座 `script/seata/dependencies.xml` 指定的同一坐标）。
- 版本：`2.6.0`，写进 `yudao-dependencies/pom.xml` 的 `<seata.version>` 并由 `dependencyManagement` 托管，
  两个 server 模块**不写版本号**。
- **不引** `spring-cloud-starter-alibaba-seata`、**不引** `io.seata:*` 旧坐标：

  | 为什么 | 说明 |
  | --- | --- |
  | `seata-all 2.6.0` 自带 `io.seata` 兼容类 | Dynamic Datasource 4.6 代理数据源时用的是 `io.seata.rm.datasource.DataSourceProxy`；这些兼容类由 `seata-all` 提供 |
  | 两套坐标并存会重复 | 同名的 `io.seata.*` 类出现两份，行为不确定（哪一份先被加载取决 classpath 顺序） |
  | 不能跟 SCA BOM 的版本 | 2.5.0 是基座 README 版本表的口径，但基座材料文档要求 2.6.x；且 SCA BOM 并不托管这个 groupId，不显式声明版本会解析失败 |

- 排除 `com.alibaba:druid`：Seata 传递 druid 1.2.25，路径比项目 Druid starter 更短，会把项目版本（1.2.28）降级。
  排除后 Seata 的 SQL 解析继续用项目 Druid。
- Jackson：`jackson-databind` + `jackson-datatype-jsr310` 本项目已有（Spring Boot 3.5 传递），无需额外声明；
  基座材料里要求补这两项是因为它的 `master-jdk25` 分支默认 Jackson 3——**本项目不适用**（已在实测中确认 undo_log 正常写入）。

### 2. 两个服务都显式声明 starter（不能只声明发起方）

- `buildcloud-module-material-server`：**发起方**（`@GlobalTransactional`）。
- `buildcloud-module-project-server`：**参与方**，同样需要 starter。
  漏了它的后果**不是报错而是静默退化**：请求照常处理、成本照常写入，只是没有 `undo_log` 与分支注册，
  发起方回滚时这一笔不会被补偿（成本永久多算）。这是本 ADR 最需要被记住的一条。

### 3. 数据源代理交给 Dynamic Datasource（与基座材料同意）

```yaml
spring.datasource.dynamic:
  seata: true            # 开启 Seata 支持（AT）
  seata-mode: AT
  datasource.master.seata: true   # 只有标了 seata: true 的数据源被代理
seata:
  enable-auto-data-source-proxy: false   # 必须关：代理只能有一层
```

`enable-auto-data-source-proxy: false` 与 `dynamic.seata: true` 是**一对**：两层代理会让同一个 DataSource
被包两次，undo_log 写两份、回滚时找不到分支。基座材料 `script/seata/seata.yaml` 的注释也是这个口径。

### 4. TC 连接方式：`grouplist` 直连（本地开发）

- `seata.registry.type: file` + `service.grouplist.default: ${SEATA_SERVER_ADDR:127.0.0.1:8091}`；
- 两个服务的 `tx-service-group` 必须**完全相同**（本项目 `buildcloud_tx_group`）——分组是把业务服务
  映射到 TC 逻辑集群的唯一依据，不一致时两边各找各的 TC，回滚找不到对方的分支；
- 不把 TC 注册进 Nacos 的理由：本地只有单 TC 实例，直连 `grouplist` 更少一层故障点，且基座材料的默认就是 `file`。
  生产（W8 部署上线）应改为 TC 注册到 Nacos + `registry.type: nacos`（见 design-seata.md §6.1）。

### 5. 不做的事（划清本 ADR 的边界）

| 不做 | 理由 |
| --- | --- |
| 不改基座任何包名/坐标（R-2） | `script/seata/` 只作为**只读参考材料**，未修改其中任何文件 |
| 不给基座 4 个服务（system/infra/bpm/gateway）加 Seata | 本项目没有"基座服务参与全局事务"的场景；加进去只会扩大 TC 故障的影响面 |
| 不把 `bc_stock_log` 的分片写入放进第一个 AT 事务 | 它是 W6 Phase 2 的分库分表主表，分片后每库需 undo_log、跨片全局锁成本上升（见 design-seata.md §6.5） |
| 不引入 Seata 的 TCC/SAGA/XA 模式 | 只需要 AT；引入多模式会让配置与排障面变大 |
| 不做 TC 生产级高可用（db 存储 + 集群） | 属 W8 部署上线范围；本地 `STORE_MODE=file` 仅供开发 |

## 影响面

| 面 | 影响 |
| --- | --- |
| 构建 | 两个 server 模块各多一个 starter 依赖（含 `seata-all` 等）；`yudao-dependencies` 多一个 `seata.version` 属性与一条 `dependencyManagement` |
| 运行 | 启动时多一条到 TC 的 Netty 长连接（日志 `NettyClientBootstrap has started`）；`GlobalTransactionScanner` 会扫描并增强带 `@GlobalTransactional` 的 Bean |
| 数据库 | **每个参与 AT 的物理库各一张 `undo_log`**（本项目两服务同库 → 一张；脚本 `sql/buildcloud/11-undo-log.sql`）；新增业务表 `bc_project_cost`（`12-project-cost.sql`） |
| 可用性 | 新增 TC 单点：TC 不可用时**新**全局事务无法 begin（出库链路快速失败），已提交的分支等 TC 恢复后补二阶段（详见 design-seata.md §6.1） |
| 配置 | 两个服务的 `application.yaml`（`seata.*` 段）+ `application-local.yaml(.template)`（`dynamic.seata` / `master.seata`） |
| 回滚预案 | 若 W6 期间 Seata 无法稳定（如本机 TC 反复挂），Phase 1 可按 spec §9 裁剪预案把出库链路降级为"本地事务 + 对账兜底"，设计文档保留——**这是明确允许的退化路径**，不是"放弃一致性" |

## 验证（本 ADR 采纳后实测）

| 项 | 证据 |
| --- | --- |
| 依赖可解析、两模块编译通过 | `mvn -o -pl <project-server>,<material-server> -am -DskipTests package` → BUILD SUCCESS |
| Seata 客户端真的连上 TC | material 日志：`NettyClientBootstrap has started` + `GlobalTransactionScanner - The needed enhancement business beans are : [seataOutboundServiceImpl]` |
| Dynamic Datasource 真的启用 Seata | material 日志：`dynamic-datasource detect ALIBABA SEATA and enabled it` |
| 跨服务全局回滚可用 | `SeataGlobalRollbackIntegrationTest`（真 MySQL + 真 TC + 真两服务）见 `docs/architecture/design-seata.md` §7.3 与 plan-w6 进度日志 |

## 备选方案与为何不选

| 备选 | 为何不选 |
| --- | --- |
| 用 `io.seata` 旧坐标 + SCA 2.5.0 | 与基座材料的 2.6.0 口径冲突；且旧坐标在新版 SCA 里支持度下降 |
| 完全不用 Seata，改用"本地消息表 + 补偿"实现同一场景 | spec §6.4 明确要求"集成 Seata AT，演示 undo_log 与回滚"，不引入就无法交付该演示；但**设计文档保留了这条替代路线的取舍对比**（design-seata.md §4），并保留为裁剪预案 |
| 让 material 直接调 project 的人事/成本 HTTP 接口，靠业务重试 | 没有原子性：材料出库后 project 若失败，库存已扣、只能人工补记，正是本 Phase 要消除的问题 |
| 把 project 的成本表复制进 material 同库，做成单库本地事务 | 违反服务边界（成本是 project 域的数据），且 W6 Phase 2 分库后立即失效 |
