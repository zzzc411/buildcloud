# 筑云 BuildCloud — 高并发韧性体系设计（resilience-design）

| 项 | 内容 |
| --- | --- |
| 定位 | **面试时可讲、可展示**的韧性体系一页纸 + 详解；不是流水账，是「为什么这么设计 + 实测多少 + 缺什么」 |
| 产出 | plan-sp-resilience Phase 5（2026-12-04） |
| 决策依据 | [ADR-008](../decisions/008-sentinel-gateway-flow-degrade.md)、spec v1.2 §3.1/§6.1/D4/D23 |
| 数字出处 | 唯一来源 [resilience-perf-report.md](../testing/resilience-perf-report.md)，遵守 R-6；本文不出现报告外的数字 |
| 阈值出处 | [thresholds.md](thresholds.md)（20 项阈值的取值/依据/热更新边界） |

---

## 1. 一页纸总览：请求进来后依次经过什么

```
浏览器 / 压测器
      │
      ▼
┌─────────────────────────────────────────────────────────┐
│ ① 网关 Sentinel 限流（WebFlux GlobalFilter, order=-90）    │
│    login-api  精确 /admin-api/system/auth/login  10 QPS/IP│
│    business-api 前缀 /admin-api/**              100 QPS/IP│
│    全局兜底                                     1000 QPS   │
│    ├─ 放行 → ②                                            │
│    └─ 拒绝 → 429 CommonResult（code=429，不是纯文本）      │
└─────────────────────────────────────────────────────────┘
      ▼
┌─────────────────────────────────────────────────────────┐
│ ② 服务侧接口限流（基座 @RateLimiter / 自研热点限流）        │
│    @RateLimiter  50/s/用户（写）、200/s/用户（读）           │
│    HotspotRateLimiter  Redis+Lua 固定窗口 按 materialId     │
│    ├─ 放行 → ③                                            │
│    └─ 拒绝 → 429 / 业务错误码 1-102-100-000                │
└─────────────────────────────────────────────────────────┘
      ▼
┌─────────────────────────────────────────────────────────┐
│ ③ 服务侧熔断降级（Servlet AOP 切面 @SentinelResource）      │
│    stock-prededuct / stock-query 两资源                   │
│    慢调用比例>50% 或 异常比例>50% → 熔断 10s               │
│    ├─ 正常 → ④ 真实业务                                   │
│    └─ 熔断 → fallback（业务可理解结果，无 DB/Redis 操作）   │
└─────────────────────────────────────────────────────────┘
      ▼
┌─────────────────────────────────────────────────────────┐
│ ④ 业务 + 缓存防护网                                       │
│    两级缓存（Caffeine+Redis）：防穿透/击穿/雪崩            │
│    Lua 原子预扣 → DB CAS → 对账 Job（防超卖三道防线）       │
└─────────────────────────────────────────────────────────┘
```

**判定顺序的原则（ADR-008 §决策 7）**：限流在前、熔断在后。
限流是「主动拒绝超量请求」，成本最低；熔断是「保护下游不被打穿」，代价是丢弃本来能服务的请求，所以最后触发。

---

## 2. 分层设计：每层解决什么、拒绝时返回什么、失败方向

### 2.1 网关限流（第一道闸）

| 项 | 内容 |
| --- | --- |
| 解决什么 | 挡住爆破登录、单 IP 高频刷接口；业务服务根本收不到超量请求 |
| 技术实现 | WebFlux 专用 `SentinelGatewayFilter`（order=-90，排在鉴权 filter 的 -100 之后）+ `GatewayFlowRule` + `ApiDefinition` 分组 |
| 代码位置 | `yudao-gateway/.../framework/sentinel/SentinelGatewayConfig.java`（规则在 `:171-182`，API 分组在 `:141-159`）、`SentinelBlockRequestHandler.java` |
| IP 维度 | `GatewayParamFlowItem.setParseStrategy(PARAM_PARSE_STRATEGY_CLIENT_IP)`，IP 提取由过滤器内置 `ServerWebExchangeItemParser` 完成 |
| 拒绝响应 | 统一 `CommonResult`：HTTP 429 + `{"code":429,"data":null,"msg":"请求过于频繁，请稍后再试"}`，Content-Type `application/json;charset=UTF-8`。**必须是 JSON**——前端 axios 拦截器只认 `code` 字段，纯文本会被当网络异常（ADR-008 §决策 5） |
| 失败方向 | **fail-open（放行）**：Nacos 连不上、配置为空时回退内置规则；规则源挂了不能变成可用性单点 |
| 关键坑 | ① ViewResolver 强注入导致云端启动失败 → 改 `ObjectProvider` 宽松注入（本项目是纯 API 网关，没有 ViewResolver bean）；② Nacos dataId 不存在时 `initial config is null` 推送空集**清空**内存规则 → converter 对 null/空集回退 `buildLocalDefaultRules()`。两个坑都是云端实测才暴露的，详见 §5 |

### 2.2 服务侧接口限流（第二道闸）

| 项 | 内容 |
| --- | --- |
| 解决什么 | 挡住「已通过网关」但单用户异常高频的操作（网关按 IP，这里按用户，维度不同） |
| 技术实现 | 基座注解 `@RateLimiter(count=50/200)`，Redisson `RRateLimiter` 令牌桶 |
| 代码位置 | `RequisitionController.java:89/102`（写 50/s）、`MaterialController.java:80`（读 200/s） |
| 拒绝响应 | 基座全局异常处理器转 `CommonResult`，code=TOO_MANY_REQUESTS |
| 失败方向 | 同网关：限流是保护层，不作为可用性单点 |
| 已知限制 | `@RateLimiter` 的 count 是**编译期常量**，基座 `RateLimiterAspect.java:50` 直接读注解、不支持 SpEL（SpEL 只用于 keyArg）→ 改阈值需重启，见 thresholds.md §4-1 |

### 2.3 热点参数限流（按资源，不是按调用方）

| 项 | 内容 |
| --- | --- |
| 解决什么 | 接口级限流按「调用方」计数，挡不住「1000 个用户每人 1 次 = 1000 QPS 全打同一个物料」的热点场景 |
| 技术实现 | 自研 `HotspotRateLimiter`：Redis + Lua **固定窗口**计数，key = `rl:hotspot:material:{id}`，O(1) 的 `INCR + 首次 EXPIRE` |
| 代码位置 | `buildcloud-module-material/.../service/protection/HotspotRateLimiter.java:130`（`tryAcquire`）、`scripts/lua/material-hotspot-ratelimit.lua` |
| 拒绝响应 | 业务错误码 `MATERIAL_RATE_LIMITED`（1-102-100-000） |
| 失败方向 | **放行**：Redis 不可用/脚本异常时返回 true——限流是保护层，不能成为可用性单点 |
| 三个设计细节 | ① 固定窗口边界 2 倍突发可接受，换 O(1) 无 zset 内存；② `EXPIRE` 只在 count==1 时设置，否则持续请求会让 key 永不过期→物料被**永久限流**；③ 配置非法（count/window≤0）显式抛错，不静默放行 |
| 为什么不用 Sentinel 热点规则 | Sentinel `ParamFlowRule` 需要在业务入口埋点 + 单独规则模型，迁移成本高于收益；两层是等价能力，保留自研反而能讲清「为什么按资源限流」 |

### 2.4 服务侧熔断降级（最后一道闸）

| 项 | 内容 |
| --- | --- |
| 解决什么 | 下游慢/挂时快速失败，不让请求堆积到 DB/Redis 造成故障放大 |
| 技术实现 | Servlet AOP 切面 `@SentinelResource(fallback=...)` + `DegradeRule`（慢调用比例 + 异常比例两套策略） |
| 代码位置 | `MaterialSentinelConfig.java`（规则 `:162/167`、切面 Bean `:167`）、`RequisitionServiceImpl.java:164`（预扣入口注解）、`StockController.java#getStock`（库存查询入口注解）、`MaterialBlockHandler.java`（fallback） |
| 拒绝响应 | fallback 返回业务可理解的 `CommonResult`，新错误码 `STOCK_PREDEDUCT_DEGRADE`(1-102-130-000)、`STOCK_QUERY_DEGRADE`(1-102-130-001)；**fallback 内零 DB/Redis 操作**（用无实例字段的静态类结构性保证） |
| 失败方向 | 面向**下游故障**兜底：下游不健康才熔断；规则源挂了则 fail-open（本地兜底规则继续生效） |
| 关键坑 | ① `@SentinelResource` 加在 Controller 直接调用的 **Service 对外入口**（`submitRequisition`），不加内部私有方法——AOP 不拦截自调用；② `sentinel-annotation-aspectj` jar 无 spring.factories，**必须手工注册 `SentinelResourceAspect` Bean**，否则注解静默失效（云端压测实测，详见 §5） |
| 探针位置差异 | 熔断 fallback 要返回 `CommonResult<StockRespVO>`，而 Service 返回 `MaterialStockDO`——类型契约决定了注解必须加在 Controller 层；预扣入口则加在 Service（V1/V2 共同路径、AOP 必经） |

### 2.5 缓存防护网（业务发展期已有，非本次新增）

| 问题 | 方案 | 代码位置 |
| --- | --- | --- |
| 穿透 | 空值哨兵 `__NULL__`（60s）+ 布隆过滤器（误判率 1%） | `TwoLevelCache.java:72` |
| 击穿 | 逻辑过期 + Redisson 锁重建 + 异步单飞（返回旧值不阻塞）；本机再加 `keyLocks` 减少 Redis 往返 | `TwoLevelCache.java:28-42, 91-98` |
| 雪崩 | TTL = 基线 + 随机抖动（600s±60s 摊成 60 桶） | `MaterialCacheProperties.java:51-65` |
| 超卖 | 三道防线：Lua 原子预扣 → DB CAS 条件更新 → XXL-Job 对账 | `scripts/lua/stock-prededuct.lua`、`MaterialStockMapper.java:120`、`StockReconcileServiceImpl.java` |

---

## 3. 熔断状态机

```
                  ┌──────────── CLOSED（正常放行）────────────┐
                  │                                            │
   慢调用比例>50%  │                                            │ 探测成功
   或异常比例>50%  │                                            │
   （统计窗口60s， │                                            │
    最少10请求）   ▼                                            │
              ┌──────────── OPEN（熔断 10s）─────────────┐       │
              │  期间请求直接走 fallback，不打下游         │       │
              └──────────────┬───────────────────────────┘       │
                             │ timeWindow=10s 到期               │
                             ▼                                   │
                      HALF_OPEN（半开，放探测请求）────成功────────┘
                             │
                             失败 → 回到 OPEN，重新计时
```

| 参数 | 取值 | 依据（thresholds.md C1-C4） |
| --- | --- | --- |
| 慢调用 RT 阈值 | 500ms | 单请求实测 P50 88ms（`perf-report-first-round.md`）的 ~5.7 倍余量 |
| 慢调用比例 | 50% | 过半请求慢 = 系统性劣化，偶发抖动不熔断 |
| 异常比例 | 50% | 业务校验失败（库存不足等 ServiceException）正常返回，不该熔断；50%+minRequestAmount 组合保证不误触发 |
| minRequestAmount | 10 | 低流量时段 2-3 个请求超时不代表整体状态（官方默认 5，这里取 10 更保守） |
| statIntervalMs | 60000ms | 申领提交是低频业务，60s 窗口比默认 1s 更能平滑评估比例 |
| timeWindow | 10s | 太短→开/半开震荡；太长→可恢复抖动被放大 |

**单测覆盖**：Phase 2 单测实证 OPEN → 熔断期请求不打到下游 → HALF_OPEN 放行 → 恢复 CLOSED（`Tests run: 11 / Skipped: 0 / Errors: 0`，出处：plan-sp-resilience Phase 2 进度日志）。

---

## 4. 动态配置：改什么、在哪改、多久生效

| 层 | dataId / 机制 | 生效时间 | 依据 |
| --- | --- | --- | --- |
| 网关限流规则 | `buildcloud-sentinel-gateway-rules`（DEFAULT_GROUP） | Nacos 推送 **≤5s**；Nacos 不可达/配置空 → 回退内置兜底规则 | thresholds.md §1/§3 |
| 熔断规则 | `buildcloud-sentinel-material-rules`（DEFAULT_GROUP） | 同上；空配置 → parser 回退本地兜底规则（防保护被静默拆除） | `MaterialSentinelConfig.java:111` |
| 缓存/热点限流/AI 限流 | `<app>-<profile>.yaml`（`spring.config.import`）+ `@RefreshScope` | 下次方法调用即生效 | `MaterialCacheProperties.java` 加 `@RefreshScope` |
| 接口级 `@RateLimiter` count | ❌ 不可热更（编译期常量） | 需重启 | thresholds.md §4-1 |
| 构造期固化项（L1 容量、BF 容量、重建线程池） | ❌ 不可热更 | 需重启 | thresholds.md §4-2 |

**20 项阈值的完整清单 + 依据分级**见 [thresholds.md](thresholds.md)。依据分三级：① 代码注释（已论证）② 压测实测（出处必须是 `docs/testing/`）③ 经验值（待校准）——不把 ③ 写成 ②。

---

## 5. 实测数据（云端，全部出自 resilience-perf-report.md）

### 5.1 环境

- 云服务器内部施压（SSH），打 `http://127.0.0.1:48080`，未从公网；4C8G，ab (ApacheBench/2.3)
- 压测前内存 7745MB 总量 / 5810MB used，Swap 4095MB；服务 8/8 全绿
- 出处：报告 §1

### 5.2 天花板（无防护基线）

| 场景 | c=50 | c=100 | c=200 | c=300 | 天花板 | P99（c300） |
| --- | --- | --- | --- | --- | --- | --- |
| 登录 QPS | 66.29 | 77.23 | 81.63 | 87.50 | **≈87 QPS** | 4884ms |
| 库存查询 QPS | 69.46 | 134.10 | 168.12 | 168.70 | **≈169 QPS** | 3673ms |

并发从 50→300，QPS 几乎不再增长，只把 P99 从 1.5s 拉到 4.9s——典型的「单请求固定成本 × 可用并行度」瓶颈，不是 DB 锁。出处：报告 §2.2/§2.3/§2.4。

### 5.3 两个云端实测缺陷（压测最有价值的产出）

| 缺陷 | 现象 | 根因 | 证据（报告） |
| --- | --- | --- | --- |
| 网关限流静默失效 | login-api 名义 10 QPS/IP，峰值单秒 169 请求却 **block=0** | Nacos dataId 不存在 → `initial config is null` → 空集覆盖清空内存规则 | 报告 §4.1 |
| 熔断静默失效 | 慢调用占比 **91.8%**（均值 983ms）远超 50% 阈值，fallback 触发 **0 次** | 全仓无 `SentinelResourceAspect` Bean；jar 无 spring.factories，注解静默失效 | 报告 §4.2 |

**这轮压测证明了一件事：部署成功 ≠ 生效。** 单测全绿、启动日志「注册完成」、规则对象存在——都不等于运行时真的拦截。只有真实施压 + 运行时 metrics（`8719/clusterNode`）才能证伪。

### 5.4 修复后复测：防护真实生效

修复（commit `0cd7656`）：网关 converter 对 null/空集回退 `buildLocalDefaultRules()`；material 注册 `SentinelResourceAspect` Bean。云端重部署后复测：

```
login-api: pass=26  block=481  total=507  block率=95%
```

| 对比项 | 修复前 | 修复后 | 说明 |
| --- | --- | --- | --- |
| login-api 拦截率 | 0%（block=0） | **95%**（block=481/507） | 同为 ab c=50 打登录；限流从「部署了」变成「生效了」 |
| business-api 误伤 | — | block=0 | 正常业务流量零误伤 |
| 服务存活 | 8/8 | 8/8 | 全程无服务被压挂 |
| 内存 used | 6440MB | 6036MB | Swap 无恶化 |

出处：报告 §8（修复后复测）。

### 5.5 数据不能证明什么（诚实边界）

- 熔断（C 组）云端**未复现**：切面已注册、链路通了，但正常流量打不出慢调用/异常比例，需故障注入；熔断状态机正确性仍由 Phase 2 单测覆盖。出处：报告 §8.5。
- 95% 拦截率是「单 IP 高并发打登录」场景，多 IP 分布式场景未测。
- 业务层登录失败（code=1002000000）与限流 429 是**两个不同层**，拦截率指 Sentinel block 计数，不含业务失败。
- 未压申领提交（写库链路，避免污染数据），写路径容量未知。
- ab 与被压服务同机（CPU 抢占），绝对值偏低，不能横向对比其他环境。

---

## 6. 选型理由

### 6.1 为什么 Sentinel，不是 Resilience4j 或混合方案

| 方案 | 结论 | 理由 |
| --- | --- | --- |
| **Sentinel（采纳）** | ✅ | spec §3.1/§6.1/D4 原文要求；一次引入拿到限流+熔断+热点参数+规则热更；面试口径清晰（「spec 计划的 Sentinel 已落地」） |
| Resilience4j | ❌ | 网关限流要自己写（Gateway 原生 `RequestRateLimiter` 是 Redis 实现，与 R4j 不通用），与 spec 口径不符 |
| 混合（网关原生 + R4j） | ❌ | 两套规则模型，运维与讲解成本高 |

### 6.2 为什么控制台不上云

8G 内存是硬约束，Dashboard 单进程约 200-300MB，且 8 个 Java 服务按分级堆紧排。规则权威源是 Nacos dataId，控制台只在本地可视化调试时起（ADR-008 §决策 3）。

### 6.3 为什么保留自研热点限流

Sentinel `ParamFlowRule` 需入口埋点 + 独立规则模型，迁移成本高于收益；两层是等价能力，保留自研反而讲得清「按资源限流 vs 按调用方限流」的区别（ADR-008 §决策 6）。

### 6.4 为什么 WebFlux 与 Servlet 接入方式不同

网关是 WebFlux，响应式链路没有 AOP 切入点语义，`@SentinelResource` 不生效，必须走 `GatewayFlowRule` + `SentinelGatewayFilter`；业务服务是 Servlet，用 `webmvc-v6x` 适配器（jakarta 命名空间，适配 Spring 6）即可（ADR-008 §决策 4）。

---

## 7. 已知缺口（诚实清单）

| # | 缺口 | 现状 | 补法 |
| --- | --- | --- | --- |
| 1 | 熔断云端未复现 | 切面已注册、状态机单测覆盖，但云端无故障注入 | 测试环境把 DB 延迟调大/注入异常，复跑 §6 命令 |
| 2 | Sentinel 控制台不上云 | 规则走 Nacos + git 记录，无可视化面板 | 需要时本地起 console 连远端 Nacos |
| 3 | 集群流控未做 | 当前单实例，规则是应用级 | 上 Token Server 做集群维度限流 |
| 4 | `@RateLimiter` count 不可热更 | 编译期常量，改阈值需重启 | 自研支持 SpEL 的注解，或改用 Sentinel FlowRule 接管 |
| 5 | 多 IP 分布式限流未测 | 只测了单 IP 场景 | 从多台机器施压验证全局 QPS 兜底 |
| 6 | 写路径容量未知 | 未压申领提交（避免污染数据） | 独立压测库 + 造数脚本 |
| 7 | 网关限流偶发 `code:500` | ab 高并发打满 worker 的瞬时抖动（非防护缺陷） | 压测器降并发或加连接池 |

---

## 8. 面试怎么讲（口语版，可直接背）

> **问：你的系统高并发怎么做的？**
>
> 「我做了四层防护，从外到内：网关 Sentinel 限流挡爆破和单 IP 高频，按 IP 每秒 10 次登录、100 次业务；服务侧接口限流按用户维度挡异常高频；再往里是热点参数限流，自研 Redis Lua 固定窗口，按物料 ID 挡『所有人抢同一个物料』；最后是熔断降级，下游慢或异常超过一半就熔断 10 秒走 fallback。顺序是限流在前熔断在后——限流成本最低，熔断是丢请求保下游，所以最后触发。」
>
> **问：为什么用 Sentinel？**
>
> 「spec 原文就要求 Sentinel，但基座没内置。我先按『不新增依赖』用基座注解 + 自研 Lua 做了限流等价实现，并如实记录了 Sentinel 特有的熔断、规则可视化、Nacos 持久化没做。后来专项补齐，走 ADR-008 引入了 Sentinel，版本由 BOM 托管不写死，控制台不上云因为 8G 内存紧张，规则权威源是 Nacos。」
>
> **问：上线后真的生效了吗？怎么验证的？**
>
> 「这里我踩了两个真实坑，都是云端压测才发现的。第一，Nacos 里没建 dataId， Sentinel 把空配置当成规则清空了，限流名义 10 QPS 实际 block=0；第二，sentinel-annotation-aspectj 的 jar 没有自动配置，不手工注册 SentinelResourceAspect 切面，@SentinelResource 静默失效，慢调用占比 91% 熔断都不触发。修复后复测，login-api 拦截率从 0 变成 95%，business-api 零误伤。**我的体会是：部署成功不等于生效，单测全绿也不等于生效，只有真实施压加运行时 metrics 才能证伪。**」
>
> **问：熔断状态机说一下？**
>
> 「CLOSED 正常放行，慢调用比例或异常比例超过 50%、统计窗口里至少 10 个请求，就进 OPEN 熔断 10 秒；期间请求直接走 fallback，不打下游；10 秒后进 HALF_OPEN 放探测请求，成功回 CLOSED，失败回 OPEN 重新计时。参数取值都有依据——500ms 是单请求 P50 的 5.7 倍余量，60 秒窗口匹配申领这种低频业务。」
>
> **问：这套体系的真实天花板？**
>
> 「云端 4C8G 实测，登录链路 87 QPS、库存查询 169 QPS，并发从 50 加到 300 QPS 基本不涨，只把 P99 从 1.5 秒拉到 4.9 秒——瓶颈是单请求固定成本乘并行度，不是数据库锁。我如实说明 ab 和服务端同机抢 CPU，绝对值偏低，不能横向对比。」

---

## 9. 关联文档

- [ADR-008](../decisions/008-sentinel-gateway-flow-degrade.md) — 选型与影响面
- [plan-sp-resilience.md](../plans/plan-sp-resilience.md) — 5 个 Phase 的产出与进度日志
- [thresholds.md](thresholds.md) — 20 项阈值清单与热更新边界
- [resilience-perf-report.md](../testing/resilience-perf-report.md) — 全部实测数字与复现命令
