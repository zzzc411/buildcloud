# 阈值盘点与动态配置治理（thresholds）

| 项 | 内容 |
| --- | --- |
| 用途 | 项目全部保护类阈值的**唯一清单**：取值、位置、依据、能否热更新、调整影响 |
| 产出时点 | plan-sp-resilience Phase 3（2026-12-04） |
| 依据分级 | **① 代码注释**（写代码时已论证）／**② 压测实测**（出处只能是 `docs/testing/`，R-6）／**③ 经验值（待 Phase 4 压测校准）**——本表不得把 ③ 写成 ② |
| 规则权威源 | ADR-008 §决策 3：Nacos 是 Sentinel 规则的唯一权威源；公共配置不动（R-4） |

## 1. Nacos dataId 清单（本项目专属，均未动公共配置）

| dataId | group | 消费方 | 内容 | 生效机制 |
| --- | --- | --- | --- | --- |
| `buildcloud-sentinel-gateway-rules` | DEFAULT_GROUP | `yudao-gateway/.../sentinel/SentinelGatewayConfig.java`（Phase 1） | `GatewayFlowRule` JSON 数组（login/business/全局兜底） | `NacosDataSource` 监听推送，秒级生效；连接失败 fail-open 降级内置规则 |
| `buildcloud-sentinel-material-rules` | DEFAULT_GROUP | `buildcloud-module-material/.../sentinel/MaterialSentinelConfig.java`（Phase 2） | `DegradeRule` JSON 数组（两资源 × 两策略，共 4 条） | 同上；空配置/清空时 parser 回退本地兜底规则，防保护被静默拆除 |
| `<app>-<profile>.yaml`（`spring.config.import`） | — | material-server / ai-server | `buildcloud.material.cache.*`、`buildcloud.ai.rate-limit.*` | Spring Cloud Nacos Config + `@RefreshScope`（见 §3 边界） |

## 2. 阈值盘点表

> 「热更新」= 改配置不重启即生效。列值：✅ / ❌（原因见 §4）。

### 2.1 网关 Sentinel 限流（dataId `buildcloud-sentinel-gateway-rules`，✅ 全部可热更新）

| # | 阈值 | 当前取值 | 位置 | 依据 | 热更新 | 调整影响 |
| --- | --- | --- | --- | --- | --- | --- |
| G1 | login-api 按 IP QPS | 10/s | `SentinelGatewayConfig.java:72`（`LOGIN_QPS_PER_IP`，本地兜底；权威值在 dataId） | ③ 经验值：单用户登录表单秒级一次，10/s 挡脚本爆破；**待 Phase 4 校准** | ✅ Nacos 推送即生效 | 过小误伤输错密码重试；过大挡不住爆破 |
| G2 | business-api 按 IP QPS | 100/s | 同上 `:77`（`BUSINESS_QPS_PER_IP`） | ③ 经验值：正常管理员操作 <1 QPS/人，100/s 已是数十倍余量；待 Phase 4 校准 | ✅ | 过小误伤批量操作；过大失去网关第一道闸意义 |
| G3 | business-api 全局 QPS 兜底 | 1000/s | 同上 `:82`（`GLOBAL_QPS`） | ③ 经验值：8G 单机演示环境（`docs/testing/cloud-perf-report.md` 实测 QPS 83）1000 为极端保护值，正常流量永不触顶 | ✅ | 设过低会误伤整体业务；它只应在大促/攻击场景触顶 |

### 2.2 服务侧 Sentinel 熔断（dataId `buildcloud-sentinel-material-rules`，✅ 全部可热更新）

| # | 阈值 | 当前取值 | 位置 | 依据 | 热更新 | 调整影响 |
| --- | --- | --- | --- | --- | --- | --- |
| C1 | 慢调用最大 RT | 500ms | `MaterialSentinelConfig.java:162/167`（`defaultRules()`，本地兜底；权威值在 dataId） | ② 部分：`docs/testing/perf-report-first-round.md` 实测 P50 88ms（单请求）；500ms 为其 ~5.7 倍余量（类注释原文） | ✅ | 调小→频繁误熔断；调大→下游劣化发现变慢 |
| C2 | 慢调用比例阈值 | 0.5 | 同上 | ① 代码注释：过半请求慢 = 系统性劣化，偶发抖动不熔断 | ✅ | — |
| C3 | 异常比例阈值 | 0.5 | `MaterialSentinelConfig.java:164/169` | ① 代码注释：业务校验失败（库存不足等正常 ServiceException）不该触发熔断，50%+minRequestAmount 组合保证不误触发 | ✅ | — |
| C4 | 熔断时长 timeWindow / minRequestAmount / statIntervalMs | 10s / 10 / 60000ms | 同上（两资源 × 两策略同参） | ① 代码注释（`MaterialSentinelConfig` 类注释逐字段论证）；待 Phase 4 故障注入校准 | ✅ | timeWindow 太短→开/半开震荡；太长→可恢复抖动被放大 |

### 2.3 接口级 `@RateLimiter`（基座注解，❌ 编译期常量）

| # | 阈值 | 当前取值 | 位置 | 依据 | 热更新 | 调整影响 |
| --- | --- | --- | --- | --- | --- | --- |
| R1 | 申领 create/submit 接口 QPS/用户 | 50/s | `RequisitionController.java:89/102`（`@RateLimiter(count=50)`） | ① 代码注释（L75-76）：正常操作秒级间隔，远低于 50/s | ❌（见 §4-1） | 改阈值需重启；过高失去防刷意义 |
| R2 | 物料目录查询接口 QPS/用户 | 200/s | `MaterialController.java:80`（`count=200`） | ① 代码注释；查询读路径放宽至写路径 4 倍 | ❌（见 §4-1） | 同上 |

### 2.4 热点参数限流 `HotspotRateLimiter`（✅ 运行期读配置，可热更新）

| # | 阈值 | 当前取值 | 位置 | 依据 | 热更新 | 调整影响 |
| --- | --- | --- | --- | --- | --- | --- |
| H1 | 单物料窗口内请求数 | 100 | `MaterialCacheProperties.HotspotRateLimit#count`（默认值；`HotspotRateLimiter.java:147` 每次调用读取） | ③ 经验值：压测场景设定 1000 并发打同一物料（spec §2.3），单物料 100/s/实例是第一道闸；**待 Phase 4 校准** | ✅（§3-2） | 过小误伤「多人同查同一物料」的正常场景 |
| H2 | 窗口长度 windowSeconds | 1s | 同上 `:203` | ① 代码注释：固定窗口边界 2 倍突发可接受，是保护 DB 单 key 的粗粒度闸门 | ✅（§3-2） | 加长窗口→平均限更低，突发抑制更强 |
| H3 | 开关 enabled / logReject | true / true | 同上 `:188/208` | ① 代码注释（压测期关 logReject 防日志盘写满） | ✅（§3-2） | — |

### 2.5 物料两级缓存 + 布隆过滤器（`MaterialCacheProperties`，✅ 大部分可热更新）

| # | 阈值 | 当前取值 | 位置 | 依据 | 热更新 | 调整影响 |
| --- | --- | --- | --- | --- | --- | --- |
| K1 | L2 物理 TTL 基线 ttlSeconds | 600s | `MaterialCacheProperties.java:51` | ① 代码注释：物理 = 2×逻辑（300s），防「逻辑过期瞬间 key 已消失」 | ✅（§3-2） | 物理 TTL < 逻辑过期会退化成串行化 |
| K2 | TTL 抖动 ttlJitterSeconds | 60s | 同上 `:65` | ① 代码注释：600s 过期点摊成 60 桶，单秒峰值 1/60，防雪崩 | ✅（§3-2） | — |
| K3 | L1 逻辑过期 logicalTtlSeconds | 300s | 同上 `:74` | ① 代码注释：与 spec §6.2 口径一致 | ✅（§3-2） | — |
| K4 | 空值哨兵 TTL nullValueTtlSeconds | 60s | 同上 `:83` | ① 代码注释：误判「刚被删」最多持续 60s | ✅（§3-2） | 过长→删除物料后 60s 内查不到；过短→穿透防护变弱 |
| K5 | 重建锁租期/等待 | 3s / 500ms | 同上 `:92/100` | ① 代码注释：单行查询毫秒级，3s 已是数量级余量 | ✅（§3-2） | — |
| K6 | L1 最大条目数 localMaxSize | 10000 | 同上 `:41` | ① 代码注释：物料主数据几千条，全量常驻 + 内存兜底 | ❌（§4-2，构造期固化进 Caffeine） | 需重启 |
| K7 | 布隆过滤器 expectedInsertions / falseProbability / rebuildBatchSize | 100 万 / 0.01 / 1000 | 同上 `:133/141/158` | ① 代码注释（spec §6.2 原文 1%） | 部分：误判率/批次运行期读 ✅；容量在启动 `tryInit` 时固化 ❌（§4-2） | 容量调小→误判率升高 |
| K8 | 缓存重建线程池大小 | 固定 4 线程 | `TwoLevelCache.java:136`（`newFixedThreadPool(4)`，硬编码） | ③ 经验值：DB 回源是 IO 密集，4 线程防重建风暴占满连接池；**待 Phase 4 校准** | ❌（§4-2，构造期固化） | 需重启；调大→重建期 DB 压力增大 |

### 2.6 AI Token 限流（`TokenRateLimiter`，✅ 运行期读配置）

| # | 阈值 | 当前取值 | 位置 | 依据 | 热更新 | 调整影响 |
| --- | --- | --- | --- | --- | --- | --- |
| A1 | RPM（请求数/分钟/用户） | 20 | `AiProperties.java:114`（默认值；`TokenRateLimiter.java:89` 每次调用读取） | ③ 经验值：防单用户刷接口；预算维度见 `TokenRateLimiter` 类注释 | ✅ | 过小影响正常连续问答 |
| A2 | TPM（token/分钟/用户） | 40000 | `AiProperties.java:115`（默认值；`TokenRateLimiter.java:108` 每次调用读取） | ③ 经验值：防单次超长上下文烧钱（类注释原文） | ✅ | 过小截断长文档问答 |
| A3 | 限流窗口 | 60s（固定，`LUA_COUNT` 参数硬编码 "60"） | `TokenRateLimiter.java:94/114` | ① 代码注释：按「分钟」摊预算的语义 | ❌（§4-3，窗口与 key 桶强耦合） | 需重启 |

## 3. 动态化机制与生效时间

1. **Sentinel 规则（G1-G3、C1-C4）**：`NacosDataSource` 监听 Nacos 推送 → `register2Property` → **秒级生效**（网关类注释口径 ≤5s）。Nacos 不可用时降级为内置/本地兜底规则（fail-open），不阻断启动。
2. **`@RefreshScope` 配置（H1-H3、K1-K5、A1-A2）**：改 Nacos dataId → RefreshEvent → bean 重建 → **下一次方法调用即生效**（代理穿透）。`MaterialCacheProperties` 已于 Phase 3 加 `@RefreshScope`（模块已引 `nacos-config` + `spring.config.import`，具备刷新通道）。
3. **热更新生效时间汇总**：Sentinel 规则 ≤5s；`@RefreshScope` 字段即时（下次调用）；其余 ❌ 项 = 重启生效。

## 4. 已知不可动态项及原因（含替代方案）

| # | 项 | 原因 | 替代方案 |
| --- | --- | --- | --- |
| 4-1 | `@RateLimiter` count（R1/R2） | 注解属性是**编译期常量**（JDK 注解规范）；基座 `RateLimiterAspect.java:50` 直接读 `rateLimiter.count()`，**不支持 SpEL**（SpEL 仅用于 `keyArg` 计算限流 key，见 `ExpressionRateLimiterKeyResolver`）。方案 A（改基座/换注解）违反 R-2（不动基座）且改动超出 Phase 3 范围 | **方案 B（已采纳）**：接受「改阈值需重启」，本表如实记录；未来如需热更新，可自研模块内定义支持 SpEL count 的注解 + 切面（不动基座），或改用 Sentinel `FlowRule`（已在 Nacos）接管这两处 |
| 4-2 | `localMaxSize`（K6）、BF 容量（K7 部分）、重建线程池（K8） | 构造期固化：`TwoLevelCache` 构造器把 `maximumSize`/线程池参数一次性传入 Caffeine/Executor；`tryInit` 只在启动时执行一次。`@RefreshScope` 重建的是 Properties bean，已持有旧引用/已完成构造的组件不回读 | 需重启；或将这几项改为运行期可变的实现（如 Caffeine `Policy` 调整）——超出 Phase 3 范围，记入 Phase 4 后备项 |
| 4-3 | AI 限流窗口 60s（A3） | 窗口长度同时决定 Redis key 的时间桶（`currentWindowKey()` 分钟取整），改窗口 = key 语义变更 | 需重启；实际无调整需求（预算按分钟摊是产品语义） |

## 5. 校准计划

- 上表所有标 **③ 经验值（待 Phase 4 压测校准）** 的项（G1/G2/G3/H1/K8），以 Phase 4 `docs/testing/resilience-perf-report.md` 的实测数据回填；校准完成后依据列改标 ② 并注明报告出处（R-6）。
- 熔断阈值（C1-C4）在 Phase 4 故障注入对照（无防护 / 仅限流 / 限流+熔断）中验证有效性，必要时经 dataId 热调。
