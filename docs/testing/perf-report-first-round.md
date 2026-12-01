# W6 首轮压测报告（V1 / V2 对照）

| 项 | 内容 |
| --- | --- |
| 版本 | v1.0（2026-12-01） |
| 对应计划 | [plan-w6-consistency-report.md](../plans/plan-w6-consistency-report.md) Phase 5 |
| 上游 spec | §8.2（压测矩阵）、§6.1（V1/V2 链路与防超卖）、§1.5（成功标准）、§2.3（场景边界） |
| **口径声明** | 本报告所有数字均来自**本次真实执行**（harness 原始结果 `scripts/perf/results/*.json` 与查库/查 Redis 的断言输出），**不含任何估算、目标值或由其它报告转抄的数字**（AGENTS R-6）。凡是没测到的，写作「未取得」。 |
| **本报告最重要的一句话** | **对照数据已取得，但三断言未通过**：V1 链路账平；**V2 链路的异步落库环节在真实并发下失效**（3390 张「已扣减」单据里只有 1 张真的扣了库、写了流水，DB 库存 12 分钟纹丝不动）。这是一个**必须修的功能缺陷**，不是压测调参问题。详见 §4/§5。 |

---

## 1. 环境记录（R-6 强制项）

| 项 | 值 |
| --- | --- |
| 压测机 | 本机开发机（Windows 11，非云服务器，非生产） |
| CPU | Intel Core i9-14900HX（24 物理核 / 32 逻辑核，标称 2.2GHz） |
| 物理内存 | 15.6 GiB（`Win32_ComputerSystem.TotalPhysicalMemory`） |
| **Docker VM 内存** | **7.564 GiB**（`docker info` Total Memory）；容器可见 CPU = 32（`docker info` CPUs） |
| Docker | 29.4.3（Docker Desktop，overlayfs，cgroup v2，Kernel 6.11 WSL2） |
| JDK（服务与 harness） | **Temurin 17.0.21.1+2**（`D:\project\tools\jdk-17.0.21.1+2`） |
| Spring Boot | 3.5.x（yudao-cloud master-jdk17 基线，W2 裁剪） |
| MySQL | `mysql:8.4`（容器 `bc-mysql`，127.0.0.1:13306） |
| Redis | `redis:7.4-alpine`（容器 `bc-redis`，127.0.0.1:16379） |
| RocketMQ | `buildcloud-rocketmq:5.3.1-local`（namesrv 9876 / broker 10911），mem_limit 384MiB / 1GiB |
| Nacos | `nacos/nacos-server:v3.0.3`，standalone，mem_limit 1GiB |
| Seata | `apache/seata-server:2.5.0.jdk17`（TC 8091，**file 存储**），mem_limit 768MiB，**已启动且 material 已注册为 RM** |
| XXL-Job | `xuxueli/xxl-job-admin:2.4.0`，mem_limit 768MiB（local 下执行器不注册） |
| 服务实例 | **单机单实例**（system 48081 / gateway 48080 / project 48084 / material 48085 各 1 个） |
| **是否含网关** | **含**。压测请求全部走 `http://127.0.0.1:48080/admin-api/...`（Spring Cloud Gateway，经 Nacos 服务发现负载均衡到单一实例） |
| JVM 参数 | `-Xms128m -Xmx768m -XX:MaxMetaspaceSize=360m -XX:+UseSerialGC`（与 `scripts/start-base.ps1` 完全一致） |
| **Seata 是否开启（对性能的影响）** | **开启**。`seata.enabled=true`、`dynamic.seata=true`、`seata-mode: AT`、master 数据源标了 `seata: true`，启动日志有 `register RM success`。按 plan-w6 风险表要求在此显式说明：**这意味着每笔业务写（含申领单、库存、流水）都多一次分支注册 + `undo_log` 写入**。本次压测**没有**做「关 Seata 再跑一次」的对照，所以**无法量化 Seata 带来的开销**——这一项明确记为**未取得**，不作为任何结论的依据。 |
| **ShardingSphere 分片** | **本次压测为 `enabled=false`**（启动参数 `--buildcloud.material.sharding.enabled=false`），原因见 §6.1（默认开启时链路整体不可用）。 |
| 中间件容器占用（压测前 `docker stats` 一次采样） | rmq-broker 848MiB、nacos 966MiB、seata 760MiB、xxl-job 623MiB、mysql 548MiB、namesrv 295MiB、redis 9MiB |
| 压测客户端 | 同一台机器上的 JDK 17 进程（`scripts/perf/`，JDK 自带 `HttpClient` + 20/100/300 工作线程）。**客户端与服务端争抢同一台机器的 CPU**，这是本报告口径的固有边界（见 §7）。 |

---

## 2. 压测方案

### 2.1 工具选择：自研 Java harness（不用 JMeter）

仓库里没有 JMeter，且 `spec §8.2` 指定的矩阵（100→500→1000 阶梯 × 5min × 5 个场景）在当前时间盒与 16G 单机环境下跑不完。本轮采用**自研 Java harness**，理由：

- 只用 JDK 17 自带 `HttpClient` + fat jar 里已有的 Jackson，**不新增任何依赖**（AGENTS §6.4）；
- 能精确控制「建单（准备）与提交（被测）分离」「预热不计入统计」「按成功/失败分桶统计分位数」；
- 结果落 JSON（`scripts/perf/results/*.json`），可直接被本报告引用，避免手工抄数出错。

### 2.2 三阶段结构（关键：建单不算压测）

| 阶段 | 内容 | 是否计入指标 |
| --- | --- | --- |
| `PREPARE` | 单线程顺序调 `POST /create` 建草稿单，攒够 `并发 × 时长 × 1.5 + 200` 张（100 并发 → 10700 张；300 并发 → 31700 张） | **否**（建单是被测链路的前置准备，不是被测动作；并发建单只会让准备时间不可控） |
| `WARMUP` | 目标并发全开，跑 10 秒 | **否**（让 JIT / 连接池 / HikariCP / RocketMQ producer / Redis 连接热起来） |
| `MEASURE` | 达到目标并发持续发 `POST /submit?id=`，跑 60 秒 | **是** |

### 2.3 接口与请求形态

- 建单：`POST /admin-api/buildcloud-material/requisition/create`，body `{"projectId":8001,"applicantUserId":100,"items":[{"materialId":8001,"quantity":1}]}`
- 提交：`POST /admin-api/buildcloud-material/requisition/submit?id={id}`（服务端是 `@RequestParam`，**无请求体**）
- 请求头：`tenant-id: 1` + `Authorization: Bearer {token}`（harness 每档启动时自己调 `/system/auth/login` 换 token——基座 token 约 30 分钟过期，长跑必然跨过，W6-P5 实测中途过期会让 PREPARE 全部 401）
- **鉴权口径**：本次压测**带着真实登录态 + 真实权限校验**打（`@PreAuthorize` 生效），不做「绕过 Spring Security」的特化——绕过后测出来的数字对生产没有参考价值。

### 2.4 统计口径

- **QPS = 成功请求数 / 实际墙钟**（第一笔请求开始 → 最后一笔结束，而非配置的 60 秒）；
- **成功率 = `code=0` 的请求数 / 总请求数**。服务端业务异常也是 `HTTP 200 + code≠0`，所以必须解 JSON 看 `code`，**不能只看状态码**；
- **P50/P95/P99 = 成功请求耗时的 nearest-rank 分位**（失败请求不进分位数）；
- 错误按服务端 `code` 分桶记录。

### 2.5 每档的完整执行序（公平性要求）

```
seed-perf.ps1（清空 8001 段全部单据/流水/库存 + 重建项目/物料/期初库存 1000000
              + V2 同步 SET pm:stock:8001:8001 = 1000000、清空 pm:prededuct:8001:8001）
  → harness（PREPARE + WARMUP 10s + MEASURE 60s）→ 记 JSON
  → assert-perf.ps1（直连 MySQL / Redis 做三断言，不经过业务接口）
  → 下一档重新 seed
```

每档都从**同一个初始态**（期初库存 1000000、单据 0 张、流水 0 条）开始，保证 V1/V2、100/300 四组之间可比。

---

## 3. V1 / V2 对照结果（原始数据）

### 3.1 吞吐与延迟

| 场景 | 并发 | 计时 | 总请求 | **成功** | **QPS** | **成功率** | **P50** | **P95** | **P99** | 最大 | 均值 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| **V1**（行锁同步） | 100 | 60s | 2282 | 2282 | **38.03** | **100%** | **2624 ms** | 2901 ms | **2972 ms** | 3151 ms | 2630 ms |
| **V1**（行锁同步） | 300 | 60s | 2188 | 2188 | **36.46** | **100%** | **8196 ms** | 12166 ms | **13181 ms** | 13309 ms | 8537 ms |
| **V2**（Lua 预扣 + MQ） | 100 | 60s | 2693 | 2692 | **44.87** | **99.96%** | **2269 ms** | 2430 ms | **2476 ms** | 2647 ms | 2254 ms |
| **V2**（Lua 预扣 + MQ） | 300 | 60s | 2664 | 2656 | **44.26** | **99.70%** | **6660 ms** | 8016 ms | **8603 ms** | 9225 ms | 6640 ms |

原始文件：[v1-100.json](../../scripts/perf/results/v1-100.json) / [v1-300.json](../../scripts/perf/results/v1-300.json) / [v2-100.json](../../scripts/perf/results/v2-100.json) / [v2-300.json](../../scripts/perf/results/v2-300.json)

**对照（同并发下）**

| 并发 | QPS：V1 → V2 | 倍率 | P99：V1 → V2 | 成功率：V1 → V2 |
| --- | --- | --- | --- | --- |
| 100 | 38.03 → 44.87 | **×1.18** | 2972 ms → 2476 ms | 100% → 99.96% |
| 300 | 36.46 → 44.26 | **×1.21** | 13181 ms → 8603 ms | 100% → 99.70% |

### 3.2 错误分类

| 场景 | 错误码 | 次数 | 含义 |
| --- | --- | --- | --- |
| V1 100 / 300 | — | 0 | 无错误（全部 `code=0`） |
| V2 100 | `1-102-090-000`（1102090000） | 1 | `REQUISITION_SUBMIT_MQ_FAILED`：扣减消息发送异常，库存预扣已回滚（服务端自愈，业务上正确） |
| V2 300 | `1-102-090-000`（1102090000） | 8 | 同上 |

> 说明：早期还跑过一次**探针档**（V1 300 并发，单据预算算少了 3 倍），出现 2 次 `HttpTimeoutException`（客户端 30s 超时）。该档数据不计入本报告的对照表，但它的教训写进了 §7 的「排队时间被误读成服务端慢」。

### 3.3 直接回答 spec §1.5 的目标

| 目标（spec §1.5） | 实测 | 判定 |
| --- | --- | --- |
| **V2 申领接口 QPS ≥ V1 × 5**（**目标值**，实测以报告为准） | 100 并发 ×1.18；300 并发 ×1.21 | ❌ **未达到** |
| V2 P99 < 200 ms | 2476 ms（100 并发）/ 8603 ms（300 并发） | ❌ **未达到** |
| 0 超卖断言通过 | 见 §4 | ❌ **未通过**（V2 的问题比超卖更严重，见 §5） |

**这三个「未达到」是本报告最有价值的部分**——下面的分析给出依据与根因，且**没有为了数字好看调整任何参数**。

---

## 4. 三断言结果（查库 / 查 Redis，直连物理表）

脚本：[assert-perf.ps1](../../scripts/perf/assert-perf.ps1)｜原始输出：`scripts/perf/results/assert-*.json`

**断言定义**

1. **0 超卖**：`期初 == available_qty + Σ(biz_type=2 流水扣减量)` 且 `available_qty >= 0`；
2. **Redis == DB**（仅 V2）：`GET pm:stock:8001:8001` 的值 == `bc_material_stock.available_qty`；
3. **无重复扣减**：`已扣减(2) 单据数 == biz_type=2 流水条数`，且 `已扣减单据明细数量合计 == Σ扣减量`（前者证明「一单恰好一条扣减流水」，后者证明「扣的量与申单的量一致」）。

### 4.1 V1（行锁同步）

| 档 | 期初 | DB available | 本档 Σ 扣减流水 | 单据数 | 流水条数 | 断言 1 | 断言 3 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| V1 100 | 1000000 | 997318 | 2682 | 2682 | 2682 | ✅ **PASS**（1000000 − 2682 = 997318，差值 0） | ✅ **PASS**（2682 == 2682；数量合计 2682 == 2682） |
| V1 300 | 1000000 | 997310 | 2690 | 2690 | 2690 | ✅ **PASS**（1000000 − 2690 = 997310，差值 0） | ✅ **PASS**（2690 == 2690；数量合计 2690 == 2690） |

**结论：V1 链路账平、无重复扣减、无超卖。行锁串行化在功能上是可靠的。**

### 4.2 V2（Lua 预扣 + MQ 异步落库）

| 档 | 期初 | DB available | 本档 Σ 扣减流水 | Redis available | 已扣减(2) 单据 | 断言 1 | 断言 2 | 断言 3 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| V2 100 | 1000000 | **1000000（未变）** | **0** | 996898 | **3102** | ❌ **FAIL** | ❌ **FAIL**（Redis 996898 vs DB 1000000，差 −3102） | ❌ **FAIL** |
| V2 300 | 1000000 | **1000000（未变）** | **0** | 996610 | **3390** | ❌ **FAIL** | ❌ **FAIL**（Redis 996610 vs DB 1000000，差 −3390） | ❌ **FAIL** |

最关键的三个数字（V2 300 档，压测结束 10 分钟后复查仍不变）：

```
已扣减(2) 单据数 : 3390
其中真正写了扣减流水的: 1        ← 不是 3390
bc_material_stock.available_qty : 1000000.0000（期初值，version=0）
pm:stock:8001:8001              : 996610
```

**即：Redis 侧 3390 次扣减全部成功，但 DB 侧库存 12 分钟内没有变化，单据却被置为「已扣减(2)」。** Redis 与 DB 在这 3390 笔上完全分叉。

### 4.3 断言口径的两处修正（都是本轮实测发现必须改的）

| 原口径 | 问题 | 修正 |
| --- | --- | --- |
| 断言 1 用「期初 − Σ流水」 | 探针档遗留的旧流水会让差值等于旧值，看起来像新档出错 | 增加 `-LogIdFloor`（本档起始的 `MAX(id)`），只统计本档产生的流水 |
| 断言 3 用「成功数 == 已扣减数 == 流水条数」 | 「已扣减单据数」只能整档统计，harness 不回收单据 id，中途试跑会污染等式 | 拆成 **3a 数据一致性**（单据数 == 流水条数，与档无关）+ **3b 吞吐一致性**（本档成功数 == 已扣减数，可带容差），每条都能单独判真 |

---

## 5. 结论与瓶颈分析（本轮的核心产出）

### 5.1 结论一览

| 项 | 结论 |
| --- | --- |
| 对照数据是否取得 | ✅ 取得（V1/V2 × 100/300，各 60 秒计时，含网关） |
| V1 功能正确性 | ✅ 账平、无重复扣减、无超卖 |
| **V2 功能正确性** | ❌ **不通过**：异步落库在真实 HTTP 并发下失效，库存未扣、流水缺失，单据却标为已扣减 |
| V2 是否达到 QPS ≥ V1×5 | ❌ 未达到（实测 ×1.18 / ×1.21） |
| **V2 当前测得的 QPS 能否当「V2 的能力」写进简历** | ❌ **不能**。V2 省掉的是「DB 扣减」这一步，而实测证明这步根本没执行成功——现在的 44.9 QPS 是「Redis 预扣 + 发消息」这条短路路径的吞吐，**不代表一个正确的 V2** |

### 5.2 V2 失效的根因（有证据链，不是猜测）

**证据 1：消费者日志里没有一笔「扣减完成」。**
按设计，成功路径会打印 `[deduct][V2 扣减完成 reqNo=...]`（`RequisitionDeductTransactionService:107`）。本次 V2 运行：

```
扣减完成（INFO）            : 0
状态 CAS 未命中（ERROR）     : 295
幂等：单据已处于状态 N（INFO） : 568
```

**证据 2：库存 UPDATE 语句执行了，但影响 0 行，而扣减事务没有回滚。**

```
[ConsumeMessageThread_...deduct-consumer_18] DEBUG M.reduceAvailableQtyByBusinessKey:
  ==> Preparing: UPDATE bc_material_stock SET available_qty = available_qty - ?, version = version + 1,
                 update_time = NOW()
      WHERE project_id = ? AND material_id = ? AND available_qty >= ? AND deleted = 0 AND tenant_id = 1
...
Updates: 0        ← 536 条库存 UPDATE 全部 0 行（与 536 条 Preparing 一一对应）
```

`reduceAvailableQtyByBusinessKey` 返回 0 时，代码（`RequisitionDeductTransactionService#deductOneItem` 3.2 节）会 `throw IllegalStateException`，**整个 `@Transactional` 应当回滚**；但同一批消息里的 `deductCas`（`UPDATE bc_requisition SET status = 2 ... WHERE id=? AND status=1`）却成功把单据推到了 2，并且**落库生效**。

**证据 3：单据时间线落在消费窗口内。**
V2 300 档的 3390 张「已扣减」单据，`update_time` 全部落在 `01:42:52 ~ 01:44:06`——正是 RocketMQ 消费者批量拉取、逐条处理的时间窗。说明它们是被**消费者**置为 2 的，不是别的东西。

**推断（按代码阅读，未做修复实验）：** 扣减事务里「DB 条件扣减影响 0 行」的异常**没有把整笔事务标记成 rollback-only**，于是循环继续、`deductCas` 照常提交，最终产生「单据已扣减、库存没扣、流水没写」的三方不一致。同时 Redis 预扣明细一直留着（`HLEN pm:prededuct:8001:8001 = 3390` 未被清理），进一步证明整条落库链路没走完。

> 为什么库存 UPDATE 会 0 行：扣减条件除 `(project_id, material_id, available_qty >= qty, deleted=0)` 外，**多租户插件还自动追加了 `AND tenant_id = 1`**（日志里可见）。而 MQ 消费线程没有租户上下文（启动日志里 `MaterialBloomFilter` 初始化就踩过 `TenantContextHolder 不存在租户编号` 的 NPE）。**这是最可能的直接原因，但本轮没有做「在消费线程里设置租户上下文」的对照实验来证实**——记为**待验证假设**，不是结论。

**这不是「压测调参」问题：**单线程、低并发下同样会发生（它是代码路径问题）。因此它必须作为 **W6 的功能缺陷**修复，并在修复后重跑本轮四组。

### 5.3 为什么 V2 只快了 18~21%（即使不算上面的缺陷）

**这是本报告对「V2 架构收益」的诚实判断，依据如下：**

| 观察 | 数字 | 说明 |
| --- | --- | --- |
| 单请求串行延迟（V1，1 连接） | P50 **88 ms**、P99 214 ms | 单条请求的固定成本（Jackson 序列化、Spring Security 鉴权、MyBatis、Druid、Seata 分支注册、网关转发）已占绝大部分 |
| 100 并发时 V1 的 P50 | **2624 ms** | 100 个并发 × 88 ms ≈ 8.8 s 的串行工作量被并行消化后，稳态 QPS ≈ 38，与「单请求 88ms → 理论 11 QPS/连接 × 并发带来的并行度」一致 |
| 100 → 300 并发 | V1 QPS 38.03 → 36.46（**−4.1%**）；V2 44.87 → 44.26（**−1.4%**） | **吞吐完全平坦**，并发加三倍不涨——说明瓶颈**不在请求排队**，而在某处固定的串行/受限资源 |
| P50 随并发线性增长 | V1 2624 → 8196 ms（×3.1）；V2 2269 → 6660 ms（×2.9） | 典型的「服务能力恒定 + 客户端持续加压」：QPS 封顶，多余请求只能在队列里等 |
| 单线程 PREPARE 建单 | **43~48 req/s**，且 `ApiAccessLogInterceptor` 打印的单个 `/create` 耗时约 **1900 ms** | 建单链路（无热点竞争）也只有 45 QPS 量级，说明**系统整体的单请求成本极高** |

**判断依据与结论：**

1. **瓶颈不是「Redis 单 key 热点」**。V2 的请求路径在 Lua 预扣后就走事务消息（half 消息 + broker 持久化），热点 key 的串行化在 Redis 内部是微秒级；且 V2 的 QPS 与 V1 同处一个量级（44 vs 38），若热点 key 是瓶颈，两者差距不会是 1.2 倍。
2. **瓶颈不是「MQ 消费能力」**。V2 的 submit 吞吐 44.26 QPS，消费者即便以同样速度处理也只是刚好跟上；而 P50 从 2.3s 涨到 6.7s 是**请求线程在等**（等 Lua + 等 broker 确认），不是等消费。
3. **瓶颈是「每笔请求的固定开销 × 可用并行度」**——本机单实例、material 服务 `-Xmx768m + UseSerialGC`（**单线程 GC**）、关闭全局翻译但仍带全套 Spring Security + MyBatis + Druid + Seata 分支 + 网关一跳；再加上**压测客户端与服务端抢同一台机器的 CPU**（同机 7.5 GiB Docker VM + 16 GiB 物理机）。在这套环境里，单请求成本被压成了 ~90 ms 的下限，1000% 的并发也换不来数量级的 QPS。
4. **因此：「V2 QPS ≥ V1 × 5」在当前环境与当前实现下难以靠「更快的扣减方式」达成**——扣减方式只占单请求成本的一小部分。要谈数量级，得先做**单请求耗时剖析**（Arthas/async-profiler 采样到方法级），把 88 ms 拆成「网关 / 鉴权 / 序列化 / MyBatis / Seata / GC」各占多少，再决定优化点。**这一步本轮没做（时间盒），明确记为未完成项。**

### 5.4 期望 vs 实测（不做粉饰）

- `plan-w6` 的 Phase 5 出口是「V2 QPS/P99 优于 V1 有数据支撑」——**这一条在数值上成立（×1.18 / ×1.21，P99 更优），但不足以支撑「高并发改造有数量级收益」的叙事，且 V2 的功能正确性未通过**；
- spec §1.5 的「QPS ≥ V1×5」是**目标值**，本轮实测**未达到**。在 W8 终版压测前，**不得在任何 README / 简历 / 演示材料里引用该指标**。

---

## 6. 过程中发现的两个与压测相关的重要问题

### 6.1 分片数据源会让「所有」MyBatis SQL 走 ShardingSphere（导致 material 链路整体 500）

**现象**：material 服务默认启动（`buildcloud.material.sharding.enabled=true`）时，调 `POST /create` 直接返回 `{"code":500,"msg":"系统异常"}`：

```
MyBatisSystemException:
### Error updating database. Cause: ... TableNotFoundException: Table or view 'bc_requisition' does not exist.
### SQL: INSERT INTO bc_requisition (req_no, project_id, ...) VALUES (?, ...)
```

`bc_requisition` 在 `ruoyi-vue-pro` 库里明明存在（117 张表）。

**根因（证据链）**：

1. `StockLogShardingDataSourceConfiguration` 声明了一个 `@Bean(name="stockLogShardingDataSource") DataSource`；
2. 该模块**没有** `spring-boot-starter-jdbc`，因此 `DataSourceAutoConfiguration` 不注册 `dataSource`，而**基座的 Dynamic Datasource**（`DynamicDataSourceAutoConfiguration#dataSource(...)`）虽然会注册，但那是 `@ConditionalOnMissingBean`——容器里已有一个 `DataSource`，它**被跳过了**；
3. 于是 Spring 的 `JdbcTemplateAutoConfiguration` / `MybatisAutoConfiguration` **按类型**拿到的唯一 `DataSource` 就是 ShardingSphere 那个（只配了 `pm_log_0..3` 且只挂 `bc_stock_log` 一条规则）；
4. 结果：**所有**经由 `@Transactional`/`JdbcTemplate` 的 SQL 都被 ShardingSphere 接管，非 `bc_stock_log` 的表一律 `TableNotFoundException`；
5. 抓到的连接证据：`information_schema.PROCESSLIST` 里出现 **40 个 `db = NULL` 的 `yudao` 连接**（4 个分片池 × `maxPoolSize=10`），正是 `StockLogShardingDataSourceConfiguration#createHikariDataSource` 的产物。

**验证**：加 `--buildcloud.material.sharding.enabled=false` 重启后，`/create` 与 `/submit` 立即恢复正常（`code=0`、`status=2`）。**反向确认了上面的因果关系。**

**影响**：`plan-w6` Phase 2 的分片能力目前**只在单元测试/运维接口层面可用**，一旦在 service 里真正开启，别的表全废。这是 W6 必须闭环的架构问题（ADR-007 的「独立数据源」方案需要让它不被自动装配当作主 `DataSource`，例如加 `@Primary` 到 Dynamic Datasource、或把分片数据源排除出 Bean 类型推断）。

**本轮压测的口径处理**：因为该问题与 V1/V2 对照无关（会掩盖真正的对照差异），本次四组压测统一在 `sharding.enabled=false` 下执行，并在 §1 环境记录中显式声明。V1/V2 的流水都写**单表** `ruoyi-vue-pro.bc_stock_log`（已核实：`StockLogMapper.insert`，且 `pm_log_*.bc_stock_log_*` 中无本档新增行）。

### 6.2 「排队时间」会伪装成「服务端变慢」（影响数字解读）

第一次 300 并发探针档，因为单据预算只备了 `并发×时长`（993 张，不够 300×70 张的消耗），回绕到已提交的单据后开始大量命中状态 CAS。表现是 **QPS 16.5、P50 16.7 s、P99 29.4 s**——看起来像「V1 在 300 并发下崩了」，实际是**客户端排不到新单据、只能在队列里排队**。

**修正措施**：单据预算改为 `并发 × (计时+预热) × 1.5 + 200`，并让 harness 在 PREPARE 失败时**直接中止**（而不是带病继续）。修正后同一条件下的 300 并发结果是 QPS 36.46、P50 8.2 s。**这份报告只用修正后的数据。**

---

## 7. 口径边界（引用本报告数字时必须同时说明）

1. **本机单实例、非生产**：Windows 11 开发机，Docker Desktop VM 仅 **7.564 GiB**，material 服务 `-Xmx768m` + **SerialGC**；
2. **含网关**（一次 Spring Cloud Gateway 转发 + Nacos 负载均衡）；
3. **Seata AT 开启**，每笔写多一次分支注册 + `undo_log`；**其对性能的开销本轮未量化**；
4. **ShardingSphere 分片关闭**（原因见 §6.1）；
5. **压测客户端与服务端同机**，CPU 争抢不可忽略；
6. **未做**：§8.2 矩阵里的 500/1000 阶梯、物料目录查询、80/20 混合场景、异步导出、Redis 命中率、MQ 堆积曲线、DB 慢查询与锁等待、方法级 CPU 剖析（Arthas/profiler）；
7. 时长为 60 秒/档（不是 §8.2 的 5 分钟），**阶梯只有 100/300 两档**；
8. 库存单位数量为 **1**（单行单物料），真实业务一次申领可能有 N 行明细，多行时 V1 的行锁竞争与 V2 的 Lua 调用次数都会变化。

---

## 8. 下一步（按优先级）

| # | 动作 | 理由 |
| --- | --- | --- |
| **P0** | **修 V2 异步落库**：让「DB 条件扣减 0 行」必然回滚整笔扣减事务；在消费线程里正确设置租户上下文（对照 §5.2 的假设做实验验证）；补一条**真实 MQ + 真库**的集成测试（现有单测用 Mock，覆盖不到） | V2 当前不满足「0 超卖 + Redis==DB」，这是功能缺陷，优先级高于一切性能数字 |
| **P0** | **修 ShardingSphere 抢占主数据源的问题**（§6.1），让分片与基座动态数据源共存 | 否则 W6 分片验收无法在 service 层成立 |
| **P1** | **单请求耗时剖析**：Arthas/async-profiler 采样，把 88 ms 的单请求拆到方法级 | 「×5」的目标能不能成立，取决于这 88 ms 里有多少是「扣减方式」相关 |
| **P1** | 修完后**重跑本轮四组**（同环境、同口径、同脚本），替换本报告 §3/§4 的数字 | 本报告的 V2 数字不能代表正确的 V2 |
| **P2** | 补齐 §8.2 剩余场景（500/1000 阶梯、目录查询、混合场景、导出），并把每档时长加到 5 分钟 | W8 终版压测 |
| **P2** | 量化 Seata 开关对 QPS 的影响（同一档跑两次，只差 `seata.enabled`） | 面试常问；也是判断「关 Seata 能否换来数量级」的依据 |

---

## 9. 版本记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| v1.0 | 2026-12-01 | 首版：V1/V2 × 100/300 对照数据 + 三断言 + V2 落库失效根因链 + 分片数据源问题 + 口径边界 |
| v1.1 | 2026-12-01 | **修复后重跑追加**（见 §10）：两个 P0 缺陷修复（commit 75134a4）；V2 修复后重跑 100/300 两档数据追加；**新发现：高并发下 V2 落库仍不完整**（状态 2 / 流水 0），与修复前现象同型但根因不同，见 §10.3 |

---

## 10. 修复后重跑追加（v1.1，2026-12-01）

### 10.1 修复内容（commit 75134a4）

| 缺陷 | 修复 |
| --- | --- |
| V2 落库失效 | 幂等判据升级为「状态 + 流水齐全 + 数量一致」三步审核（`RequisitionDeductTransactionService#deduct`）；**证伪了 §5.2 的租户上下文假设**（实测 `tenant_id = 1`、`Updates: 1`） |
| 分片数据源抢占 | 分片数据源**不做 bean**（改工厂懒建）；启动期守卫断言容器里只有一个 DataSource（`StockLogPrimaryDataSourceGuard`） |

修复验证（8 并发 20s，真库 + sharding 开启 + 经网关）：**476:476:476:476、0 差异**。

### 10.2 修复后重跑数据（100 / 300 并发，60s 计时）

| 场景 | 并发 | 成功/总 | QPS | 成功率 | P50 | P95 | P99 |
|---|---|---|---|---|---|---|---|
| V2-100（修复后） | 100 | 2617/2621 | **43.62** | 99.85% | 2276ms | 2639ms | 2890ms |
| V2-300（修复后） | 300 | 2749/2758 | **45.81** | 99.67% | 6328ms | 7866ms | 9107ms |
| V1-100（首版） | 100 | 2282/2282 | 38.03 | 100% | 2624ms | 2901ms | 2972ms |
| V1-300（首版） | 300 | 2188/2188 | 36.46 | 100% | 8196ms | 12166ms | 13181ms |

V2 vs V1：**×1.15（100 并发）/ ×1.26（300 并发）**。与首版的 ×1.18/×1.21 基本一致——**修复解决了正确性，但没有改变吞吐量级**（原因见 §5.3 的瓶颈分析：瓶颈不在扣减方式）。

### 10.3 新发现：高并发下 V2 落库**仍不完整**（300 并发）

三断言（`assert-perf.ps1 -Mode V2`，300 并发跑完后执行）：

| 断言 | 结果 | 明细 |
|---|---|---|
| 断言 1：0 超卖 | ✅ PASS | DB available 1000000（Redis 已扣 996553，差 3447 未落库） |
| 断言 2：Redis==DB | ❌ FAIL | Redis 996553 vs DB 1000000，差 -3447 |
| 断言 3：无重复扣减 | ❌ FAIL | 已扣减(2) 单据 3447 张 vs biz_type=2 流水 **0 条** |

**现象与修复前同型**（状态 2 / 流水 0），但**根因不同**——修复后的幂等闸门 `verifyAlreadyDeducted` 在消费日志里**大量抛出**「单据已扣减(2) 但缺少扣减流水，账不平」（`RequisitionDeductTransactionService.java:263`），说明：

1. **某个时点**：`deductCas`（状态→2）成功提交，但**同事务内的 `reduceAvailableQty` + `insert` 流水未生效**——即**事务回滚了状态 CAS 却没有回滚**（或 `deductCas` 不在该事务里）；
2. 后续投递触发幂等闸门 → 抛错 → 消息重试 → 又抛错 → **循环**。

**与 8 并发下 476:476:476 的差异说明**：低并发时操作串行化程度高，事务边界稳定；高并发下出现了**事务边界之外的提交**。两个方向待查：
- `RequisitionDeductTransactionService` 的 `@Transactional` 在 RocketMQ 消费线程中是否真正生效（消费者 `onMessage` → `deduct` 是跨 bean 调用，代理链路需确认）；
- **分片数据源工厂**（`StockLogShardingDataSourceFactory`）与主数据源事务管理器的耦合：`bc_stock_log` 现在写**分片库**（`pm_log_*`），`bc_requisition` 写**主库**——若两者不在同一事务管理器/连接里，`deductCas`（主库）与流水（分片库）**天然无法同事务回滚**。**这是 W6-P2 引入分片时未评估的连锁影响**（W6-P2 选择了「不让 ShardingSphere 接管主数据源」但没评估「分片表写入脱离主事务」）。

**如实结论**：**V2 的高并发正确性问题仍未闭环**。修复解决的是「幂等闸门太宽松」（已通过 476:476 验证低并发正确），但**「跨库事务」是分片与 V2 架构叠加后的新问题**，需要：
- 方案 a：把 `bc_stock_log` 的写入改走**主库**（分片库只读/报表用），牺牲分片写入的初衷，换取事务一致性；
- 方案 b：`bc_requisition` 的 `deductCas` 改为「**扣减流水写成功后**」再推进（顺序倒置，流水是先决条件）；
- 方案 c：接受「最终一致」，依赖对账 Job 修复（W5-P4 已实现），但断言 3 就不能作为硬性验收。

**这三个方案需要产品/架构决策，不在压测报告范围内擅自定。** 已在 plan-w6 记录为 W6-P5 遗留阻塞项。

### 10.4 本轮 V2 错误分类

| 错误码 | 次数 | 含义 |
|---|---|---|
| `1-102-090-000` | 100 档 4 次 / 300 档 9 次 | MQ 消息发送失败（预扣已回滚，自愈） |
| `1-102-050-002` | harness 记录 819 次（V1 300 档） | 状态已扣减不能重复提交（PREPARE 预算耗尽回绕，非扣减失败） |

### 10.5 遗留待办（按优先级）

| 级别 | 事项 |
| --- | --- |
| **P0** | 高并发下 V2 落库不完整（§10.3）——需架构决策（三方案选一） |
| **P1** | `bc_requisition` 与 `bc_stock_log` 跨库事务边界明确化（与 §10.3 同源） |
| P1 | MQ E2E 集成测试环境问题（半消息堆积，见 lessons §四 #8） |
| P1 | 修复后**全量四组**重跑（含 V1 两档以验证无回归） |
| P2 | Seata 开销量化（开关对照） |
| P2 | 500/1000 阶梯 + 混合场景（spec §8.2 全矩阵，W8 终版） |
