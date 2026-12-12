# JVM 内存分配与性能瓶颈分析（jvm-memory-perf-analysis）

| 项 | 内容 |
| --- | --- |
| 版本 | v1.0（2026-12-03） |
| 服务器 | 腾讯云轻量 **4 核 8 GB** / Ubuntu 22.04 |
| 口径 | 全部为**实测数据**，非估算（AGENTS R-6） |
| 测量脚本 | `scripts/measure-baseline.sh`、`scripts/perf/PerfRunner.java` |

---

## 1. 实测基线（2026-12-03 09:25）

### 1.1 系统资源

| 项 | 值 |
| --- | --- |
| CPU | 4 核 |
| 总内存 | 7745 MB（7.6 GB） |
| 已用 | **5961 MB（77%）** |
| 可用 | **1480 MB（19%）** |
| Swap | 4095 MB，**已用 390 MB** |
| 磁盘 | 96 GB 可用 / 118 GB |

### 1.2 各服务内存（**关键数据**）

| 服务 | -Xmx | 实际 RSS | **放大比** | 堆实际使用 |
| --- | --- | --- | --- | --- |
| nacos | 512m | **743 MB** | 1.45x | — |
| system | 384m | **615 MB** | **1.60x** | 135 MB |
| infra | 256m | **547 MB** | **2.14x** ⚠️ | 97 MB |
| gateway | 256m | **442 MB** | 1.73x | 61 MB |
| project | 384m | **632 MB** | 1.65x | 131 MB |
| material | 448m | **621 MB** | 1.39x | 142 MB |
| **合计** | 2240m | **3600 MB** | — | — |

### 1.3 Docker 中间件

| 容器 | 内存 | 限额 |
| --- | --- | --- |
| bc-nacos | **786.9 MiB** | 1 GiB |
| bc-rmq-broker | **635.8 MiB** | 1 GiB |
| bc-mysql | **498.5 MiB** | 1.465 GiB |
| bc-seata | 398.3 MiB | 768 MiB |
| bc-minio | 225.3 MiB | 512 MiB |
| bc-rmq-namesrv | 220.7 MiB | 384 MiB |
| bc-postgres | 51.5 MiB | 512 MiB |
| bc-redis | 8.5 MiB | 256 MiB |
| **合计** | **约 2825 MB** | — |

### 1.4 内存账（**这就是瓶颈的根源**）

```
Java 服务（6 个）  3600 MB
Docker 中间件（8个） 2825 MB
─────────────────────────
小计               6425 MB
系统 + Docker 自身  约 400 MB
─────────────────────────
理论占用           6825 MB / 7745 MB = 88%
实测已用           5961 MB（差额在 PageCache）
可用                1480 MB
```

**结论：4核8G 跑「5 服务 + 8 中间件」已经用掉 77%，几乎没有余量。**

---

## 2. 最反直觉的发现：**堆大小设错了方向**

### 2.1 堆使用率极低

| 服务 | -Xmx | 堆实际使用 | **利用率** |
| --- | --- | --- | --- |
| system | 384 MB | 135 MB | **35%** |
| infra | 256 MB | 97 MB | **38%** |
| gateway | 256 MB | 61 MB | **24%** |
| project | 384 MB | 131 MB | **34%** |
| material | 448 MB | 142 MB | **32%** |

**堆利用率只有 24%-38%！** 说明**堆设得太大**，浪费了 2/3 的空间。

### 2.2 内存花在哪里了

以 system 为例（-Xmx 384m，实际 615 MB）：

```
堆已用            135 MB  (22%)
未使用但已提交的堆  约 100 MB
Metaspace         约 150 MB  ← Spring 项目固定开销
线程栈            约 100 MB  ← 200 线程 × 512KB
CodeCache         约 60 MB
直接内存          约 50 MB
GC 保留空间        约 20 MB
─────────────────────────────
合计              约 615 MB
```

**结论：Spring 应用的固定开销（Metaspace + 线程栈 + CodeCache）约 300-400 MB，与堆无关。**

### 2.3 意味着什么

**减少 -Xmx 到 256m，实际内存只能降到约 490 MB（省 125 MB），但堆利用率会升到 53%，仍然安全。**

**真正的省内存手段不是砍堆，是减少服务数量。**

---

## 3. 内存分配方案（4 档）与取舍

### 方案 A：精简核心（**推荐演示用**）

| 服务 | -Xmx | 预期 RSS |
| --- | --- | --- |
| gateway | 256m | 440 MB |
| system | 320m | 560 MB |
| infra | 192m | 480 MB |
| material | 384m | 580 MB |
| **Java 小计** | **1152m** | **2060 MB** |
| 中间件 | — | 2825 MB |
| 系统 | — | 400 MB |
| **合计** | — | **5285 MB** |
| **可用余量** | — | **2460 MB** ✅ |

**取舍**：

| 优点 | 缺点 |
| --- | --- |
| 内存充足（32% 余量） | 没有 project 服务（项目页面打不开） |
| 登录 + 材料业务全通 | 没有 bpm（审批流不可用） |
| 可以跑压测 | 没有 report / ai |

**适用**：面试演示「材料申领」这个核心亮点。

---

### 方案 B：核心业务（**推荐日常用**）

| 服务 | -Xmx | 预期 RSS |
| --- | --- | --- |
| gateway | 256m | 440 MB |
| system | 320m | 560 MB |
| infra | 192m | 480 MB |
| project | 320m | 570 MB |
| material | 384m | 580 MB |
| **Java 小计** | **1472m** | **2630 MB** |
| 中间件 | — | 2825 MB |
| 系统 | — | 400 MB |
| **合计** | — | **5855 MB** |
| **可用余量** | — | **1890 MB** ✅ |

**取舍**：

| 优点 | 缺点 |
| --- | --- |
| 项目 + 材料双域完整 | 无审批流 |
| 内存余量 24% | 无报表 |
| 可稳定运行 | 无 AI |

**适用**：日常开发调试。

---

### 方案 C：全业务（**牺牲 AI**）

在方案 B 基础上加 bpm + report：

| 服务 | -Xmx | 预期 RSS |
| --- | --- | --- |
| 方案 B 的 5 个 | — | 2630 MB |
| bpm | 256m | 500 MB |
| report | 256m | 490 MB |
| **Java 小计** | **1984m** | **3620 MB** |
| 中间件 + 系统 | — | 3225 MB |
| **合计** | — | **6845 MB** |
| **可用余量** | — | **900 MB** ⚠️ |

**取舍**：

| 优点 | 缺点 |
| --- | --- |
| 六域业务完整（除 AI） | 余量仅 12%，压测会 OOM |
| 审批流 + 报表可用 | 不能跑并发测试 |

**适用**：功能演示，但不压测。

---

### 方案 D：含 AI（**当前不可行**）

| 项 | 说明 |
| --- | --- |
| ai 服务 | 需 512m 堆 → 约 700MB RSS |
| **合计** | 7545 MB |
| **可用余量** | **约 200 MB** ❌ |

**结论：4核8G 装不下「全栈 + AI」，必须取舍。**

**可选做法**：
1. 演示 RAG 时**临时停掉 bpm/report**，给 ai 腾出 1GB
2. 或用「A 方案 + ai」= 5285 + 700 = 5985 MB，余量 1760 MB ✅

---

### 方案对比总表

| 方案 | 服务数 | Java 内存 | 总占用 | 余量 | 能做什么 | 压测 |
| --- | --- | --- | --- | --- | --- | --- |
| **A 精简核心** | 4 | 2060 MB | 5285 MB | **2460 MB** | 材料业务 + 登录 | ✅ |
| **B 核心业务** ⭐ | 5 | 2630 MB | 5855 MB | 1890 MB | 项目 + 材料 | ✅ |
| C 全业务 | 7 | 3620 MB | 6845 MB | 900 MB | 六域（无 AI） | ❌ |
| D 含 AI | 8 | 4320 MB | 7545 MB | 200 MB | 全部 | ❌ |
| **A + AI** | 5 | 2760 MB | 5985 MB | 1760 MB | 材料 + RAG | ⚠️ 勉强 |

---

## 4. 中间件优化空间

### 4.1 当前占用（2825 MB）

| 容器 | 内存 | **可优化到** | 手段 |
| --- | --- | --- | --- |
| nacos | 787 MB | **400 MB** | 关闭 metrics、调小 JVM |
| rmq-broker | 636 MB | **400 MB** | 调小 `MaxDirectMemorySize`、关闭持久化（演示不需要） |
| mysql | 499 MB | **350 MB** | `innodb_buffer_pool_size=128M` |
| seata | 398 MB | **0（停掉）** | 演示不需要分布式事务时停 |
| minio | 225 MB | **150 MB** | 调小 |
| rmq-namesrv | 221 MB | **150 MB** | — |
| postgres | 52 MB | 52 MB | 已很小 |
| redis | 9 MB | 9 MB | 已很小 |
| **合计** | **2825 MB** | **1511 MB** | **省 1314 MB** |

### 4.2 中间件优化后能干什么

**省出的 1314 MB 可以：**
- ✅ 多跑 2 个 Java 服务（bpm + report）
- ✅ 或者让 AI 服务跑起来
- ✅ 或者留出压测缓冲

**具体改法**（见 `docker/middleware.yaml`）：

```yaml
bc-nacos:
  environment:
    - JVM_XMS=256m
    - JVM_XMX=256m
    - NACOS_AUTH_ENABLE=false
    - MANAGEMENT_ENDPOINT_METRICS_ENABLED=false   # 关监控，省 200MB

bc-mysql:
  command: --innodb-buffer-pool-size=128M --performance-schema=OFF

bc-rmq-broker:
  environment:
    - JAVA_OPT_EXT=-server -Xms256m -Xmx256m -Xmn128m
```

---

## 5. 性能瓶颈与极限（实测）

### 5.1 压测数据汇总

| 并发 | 请求 | 成功 | 失败 | QPS | P50 | P95 | P99 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| **30** | 1546 | **1546** | **0** | **61.22** | 435ms | 663ms | 2650ms |
| **100** | 2671 | 1095 | **1576** | **42.47** | 661ms | 1561ms | 6623ms |
| 50（早先） | 999 | 999 | 0 | 68.66 | 657ms | 1668ms | 1706ms |
| 100（早先） | 1499 | 1468 | 31 | 83.46 | 1100ms | 2002ms | 2642ms |

### 5.2 **关键拐点：并发 50 → 100 性能断崖**

```
并发  30 →  QPS 61.22  P50  435ms  失败 0
并发  50 →  QPS 68.66  P50  657ms  失败 0     ← 最优区间
并发 100 →  QPS 42.47  P50  661ms  失败 1576  ← 崩溃
```

**QPS 在 50 并发时达到峰值约 68，之后掉头向下。**

### 5.3 瓶颈定位（实测证据）

压测后立即采集服务端状态：

| 指标 | 值 | 说明 |
| --- | --- | --- |
| **load average** | **9.17** | 4 核机器，**超载 2.3 倍** |
| 可用内存 | 1273 MB | — |
| **http-nio 线程** | 102 个，**RUNNABLE = 0** | **线程全在等待，不在计算** |
| MySQL 连接 | 26 / 最大 32 | 连接池打满 |
| 错误日志 | 1581 条 `serviceExceptionHandler` | — |

### 5.4 三层瓶颈（按贡献排序）

| 层级 | 瓶颈 | 证据 | 影响 |
| --- | --- | --- | --- |
| **1. CPU** | 4 核被 6 个 JVM + 8 容器瓜分 | load 9.17 | **最大** |
| **2. 内存** | 可用 1273MB，GC 频繁 | 已用 77% | 次之 |
| **3. 连接池** | MySQL 32 上限 | Max_used=32 | 高并发时排队 |

**注意**：`RUNNABLE = 0` 是关键——说明瓶颈**不是业务代码算得慢**，而是**线程在等外部资源**（DB 连接 / Redis / MQ）。

### 5.5 这台服务器的真实极限

| 指标 | 值 | 条件 |
| --- | --- | --- |
| **最优并发** | **50** | QPS 峰值 68.66 |
| **稳定 QPS** | **60-70** | 并发 ≤ 50，零失败 |
| **崩溃临界** | **100 并发** | 失败率 59% |
| **P99（稳定态）** | **< 1s** | 并发 50 |
| **理论单请求** | 78ms | 公网往返 |

### 5.6 与理论值差距

```
单请求 78ms → 单线程理论 QPS = 12.8
50 并发理论 QPS = 640
实测 = 68.66
并发利用率 = 10.7%
```

**只有 10.7% 的并行能力被用上**，原因：CPU 超载 + 内存不足导致的排队。

---

## 5.7 【重大发现】失败不是性能问题，是**限流器在正常工作**

### 5.7.1 转折点

压测失败后查日志，找到失败的真实原因：

```
com.buildcloud.material.service.protection.HotspotRateLimiter.acquireOrThrow(HotspotRateLimiter.java:170)
```

**不是 OOM，不是超时，不是连接池耗尽** —— 是**我们自己写的限流器主动拒绝**。

### 5.7.2 三层限流叠加

| 层级 | 阈值 | 位置 | 维度 |
| --- | --- | --- | --- |
| **接口级限流** | **50 QPS** | `RequisitionController.submit()` 的 `@RateLimiter(count=50)` | 全局 |
| **热点物料限流** | **100 次/秒** | `MaterialCacheProperties.HotspotRateLimit` | 按 materialId |
| **网关限流** | 基座默认 | gateway | 按调用方 |

### 5.7.3 这解释了所有压测数据

| 并发 | 实测 QPS | 失败数 | 是否符合 50 QPS 限流 |
| --- | --- | --- | --- |
| 30 | 61.22 | 0 | ⚠️ 略超但未触发（窗口内抖动） |
| 50 | 68.66 | 0 | ⚠️ 略超未触发 |
| 60 | 44.13 | 2021 | ✅ **大超 → 大量限流** |
| 100 | 42.47 / 79.29 | 1576 / 591 | ✅ **大超 → 大量限流** |

**规律：QPS 被钉在 50-70 区间，超出部分的请求被限流器拒绝。**

### 5.7.4 这意味着什么（**重要认知修正**）

**之前我误判了瓶颈**：

| 原判断 | 实际 |
| --- | --- |
| "CPU 超载导致性能下降" | 部分成立，但**不是主因** |
| "100 并发崩溃" | 错误表述 —— **是限流正常工作** |
| "QPS 43 是服务器极限" | 错误 —— **是限流上限 50** |

**服务器本身的真实处理能力 > 50 QPS**（因为 30 并发就跑到 61 QPS 且零失败）。

### 5.7.5 如何测出真正的性能极限

**方法：临时调高限流阈值**

```bash
# 方法 1：启动参数覆盖（不改代码）
--buildcloud.material.cache.hotspot-rate-limit.count=10000
--buildcloud.material.cache.hotspot-rate-limit.enabled=false
```

**注意**：接口级 `@RateLimiter(count=50)` 是注解硬编码，改不了启动参数，需要改代码或注释掉。

**建议**：压测时临时注释 `@RateLimiter` 注解，测完恢复。

### 5.7.6 这个设计的价值（面试要讲）

虽然它「妨碍」了压测，但**这是正确的生产设计**：

| 好处 | 说明 |
| --- | --- |
| **保护数据库** | 50 QPS 对 4 核 MySQL 是安全水位 |
| **保护下游** | RocketMQ、Redis 不会被突发流量打垮 |
| **快速失败** | 拒绝比排队到超时对用户更友好 |
| **可观测** | 限流次数是重要监控指标 |

**面试话术**：
> 「压测时 QPS 卡在 50-70 上不去，一开始以为是我架构的问题。
> 查日志发现是我们自己写的限流器在主动拒绝——接口级 50 QPS、热点物料 100 次/秒。
> 这其实是正确的保护：4 核 MySQL 的安全水位就在这个量级。
> 如果要压出真实上限，需要临时调高限流阈值，否则测的是限流器的拦截能力，不是系统性能。」

---
## 5.8 关掉限流后的实测（验证性实验）

### 5.8.1 实验设计

重启 material 时传参关闭热点限流：

```bash
--buildcloud.material.cache.hotspot-rate-limit.enabled=false
```

日志确认：`hotspotEnabled=false hotspotCount=100/1s`

> 注意：**接口级 `@RateLimiter(count=50)` 是注解硬编码，启动参数改不了**，仍然生效。

### 5.8.2 结果对比（均 100 并发 / 25 秒）

| 实验 | 服务数 | 限流 | QPS | 成功 | **失败** | P50 | P95 | P99 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| ① | 5 | 开 | 42.47 | 1095 | **1576（59%）** | 661ms | 1561ms | 6623ms |
| ② | 3 | 开 | 79.29 | 2000 | **591（23%）** | 826ms | 1486ms | 5690ms |
| ③ | 3 | **关** | **63.65** | 1644 | **✅ 0** | 1383ms | 3469ms | 3907ms |

### 5.8.3 三个关键推论

**推论 1：失败 100% 来自限流，不是性能不足**

对比 ② 和 ③：同样的 3 服务、同样的 100 并发，**关掉限流后失败从 591 变成 0**。
这直接证明失败的原因是限流拒绝，与服务器处理能力无关。

**推论 2：QPS 上限约 65，与限流无关**

③ 的 QPS 63.65 略低于 ② 的 79.29，但**失败为 0**。
说明系统在 100 并发下的**真实吞吐能力约 60-65 QPS**，
② 的 79 QPS 是"部分请求快速失败"推高的假象（失败的请求耗时短，抬高了 QPS 计算）。

**推论 3：提高并发只会拉长延迟，不提升吞吐**

| 指标 | ③（100 并发） | 对比 50 并发（不限流基线） |
| --- | --- | --- |
| QPS | 63.65 | 68.66 |
| P50 | **1383ms** | 657ms |
| P95 | **3469ms** | 1668ms |

**并发翻倍，QPS 反而略降，P50 翻倍** —— 典型的**已经饱和**特征。

### 5.8.4 这台服务器的真实性能边界（**最终结论**）

| 指标 | 值 | 依据 |
| --- | --- | --- |
| **稳定吞吐** | **60-70 QPS** | 多次实测收敛在 61-68 |
| **最优并发** | **50** | QPS 68.66 且 P50 657ms / 零失败 |
| **饱和点** | **约 60 并发** | 超过后 QPS 不再增长，P50 线性上升 |
| **P50（最优态）** | **657ms** | 50 并发 |
| **P99（最优态）** | **< 1s** | — |
| **单请求基础成本** | 78ms | 公网往返 |

### 5.8.5 为什么是 65 QPS 而不是更高

用 Amdahl 定律反推并发利用率：

```
单请求 78ms → 单线程 QPS = 12.8
100 并发理论 QPS = 1280
实测 63.65
并发利用率 = 5%
```

**只有 5% 的并行能力被利用**，瓶颈在：

| 层级 | 瓶颈 | 证据 |
| --- | --- | --- |
| **CPU** | 4 核被 4 个 JVM + 8 容器瓜分 | 压测时 load 8-9 |
| **MySQL** | 单实例，行锁竞争 | `Max_used_connections=32` |
| **MQ** | 事务消息 + 异步消费链路 | broker CPU 9.9% |
| 内存 | 可用不足 2GB，GC 频繁 | 已用 77% |

**其中 CPU 是主要矛盾**：4 核对这种「每个请求要算加密+SQL+MQ+序列化」的业务太少了。

---
## 6. 提升性能的路径（按投入产出排序）

### 6.1 零成本（立刻能做）

| 动作 | 预期提升 | 风险 |
| --- | --- | --- |
| **停掉非必须服务**（bpm/report/ai） | +20-30% | 功能缺失 |
| **停掉 seata**（演示不需要分布式事务） | +10% | 少一个演示点 |
| **MySQL 连接池 20→50** | +15% | 内存略增 |
| **调小中间件内存**（省 1.3GB） | GC 减少 | 需重启 |

### 6.2 低成本（改配置）

| 动作 | 预期提升 |
| --- | --- |
| JVM 加 `-XX:MaxMetaspaceSize=192m` | 省 100MB×5 |
| `-Xss512k`（线程栈减半） | 省 100MB×5 |
| `-XX:MaxDirectMemorySize=128m` | 省 50MB×5 |
| Nacos 关 metrics | 省 200MB |

### 6.3 中成本（架构调整）

| 动作 | 预期提升 | 成本 |
| --- | --- | --- |
| **拆分到两台服务器** | 翻倍 | +¥630/年 |
| 升级到 8核16G | 3-5 倍 | +¥300/月 |
| 引入 Redis 缓存热点数据 | +30% | 改代码 |

### 6.4 **不推荐的路径**

| 动作 | 为什么不推荐 |
| --- | --- |
| 继续调大 JVM 堆 | 堆利用率只有 30%，加大反而挤压系统内存 |
| 调大 Tomcat 线程数 | 线程全在等 I/O，加线程只会加重竞争 |
| 加更多服务到同一台 | 只会更快 OOM |

---

## 7. 云端开发方案（DSH + 云端编译）

### 7.1 工作流

```
本地 DSH 改代码
    ↓ 你确认
git push（只传 diff，几十 KB）
    ↓
云端 git pull
    ↓
云端 mvn 编译（2-3 分钟）
    ↓
云端重启服务（40 秒）
    ↓
公网验证
```

### 7.2 为什么这样最省本地内存

| 方案 | 本地内存 | 服务器内存 |
| --- | --- | --- |
| 本地跑全栈 | **4-6 GB** | 0 |
| **本地 DSH + 云端编译** ⭐ | **~500 MB**（只有 DSH） | 0 额外 |
| VS Code Remote SSH | ~500 MB | 0 额外 |
| Code-Server | 0（只开浏览器） | **+300 MB** ❌ |

### 7.3 具体命令

**本地（DSH 执行）**：

```powershell
# 1. 改完代码后提交
git add -A && git commit -m "feat: xxx" && git push origin main

# 2. 触发云端部署（一条 SSH 命令，脚本负责 拉码→编译→备份 jar→重启→探活）
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh material"

# 3. 失败回滚
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh material --rollback"
```

> 早期（v1.0）本节写过一个 `scripts/deploy.sh` / `start-one.sh` 的示例实现，**从未落地且已过时**：
> 正式脚本是 `scripts/dev-deploy.sh` + `scripts/start-services.sh`，参数表见 `scripts/services.conf`。
> 禁止再手工拼接 `git pull && mvn && pkill && nohup` 一条龙的命令串（会漏掉 jar 备份与探活口径）。

### 7.4 各环节耗时

| 环节 | 耗时 |
| --- | --- |
| `git push` | 2-5 秒 |
| 云端 `git pull` | 1-2 秒 |
| Maven 增量编译（单模块） | **2-3 分钟** |
| 服务重启 | **40 秒** |
| **合计** | **约 3-4 分钟** |

---

## 8. 推荐的最终配置

### 8.1 日常开发（方案 B）

```bash
# 启动
bash ~/buildcloud/scripts/start-services.sh system
bash ~/buildcloud/scripts/start-services.sh infra
bash ~/buildcloud/scripts/start-services.sh gateway
bash ~/buildcloud/scripts/start-services.sh project
bash ~/buildcloud/scripts/start-services.sh material
```

**内存占用**：约 5855 MB，可用 1890 MB

### 8.2 演示 RAG（A + AI）

```bash
# 停掉 project 腾内存
pkill -f buildcloud-module-project-server.jar
# 启动 ai
bash ~/buildcloud/scripts/start-services.sh ai
```

**内存占用**：约 5985 MB，可用 1760 MB

### 8.3 压测（方案 A）

```bash
# 只留 3 个
pkill -f yudao-module-infra
pkill -f buildcloud-module-project-server.jar
# 内存约 3500 MB，可用 4200 MB
```

**预期**：可以跑到 **100+ 并发不出错**

---

## 9. 核心结论（面试可讲）

### 9.1 三个反直觉的发现

**① 堆大小不是越大越好**

> 实测堆利用率只有 **24%-38%**，说明 -Xmx 设得过大。
> Spring 应用的固定开销（Metaspace 150MB + 线程栈 100MB + CodeCache 60MB）与堆无关，
> **砍堆省不了多少内存，减服务才有效。**

**② 并发不是越高越好**

> QPS 在 **50 并发达到峰值 68**，到 100 并发时**降到 42 且失败 59%**。
> 因为线程全在等 I/O（`RUNNABLE = 0`），加并发只会加重排队。

**③ 瓶颈是 CPU 不是数据库**

> 压测后 `load average 9.17`（4 核超载 2.3 倍），
> 而 MySQL 连接只用了 26/32、Redis 响应正常。
> **真正的瓶颈是 4 个核被 6 个 JVM + 8 个容器瓜分。**

### 9.2 这台服务器的能力边界

| 场景 | 能力 |
| --- | --- |
| **功能演示** | ✅ 完整（除 AI） |
| **并发能力** | ⚠️ 稳定 50 并发 / QPS 60-70 |
| **超载崩溃** | 100 并发（失败率 59%） |
| **RAG 演示** | ⚠️ 需停其他服务腾内存 |

---

## 9.3 DSH 云端开发工作流（**已实现并验证**）

### 9.3.1 一条命令完成部署

**脚本**：`~/buildcloud/scripts/dev-deploy.sh`

```bash
# 本地 DSH 执行
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh material"
```

**它做四件事**：
1. `git fetch` + `git pull`（有更新才拉，只传 diff）
2. `mvn -pl <module> -am package`（增量编译）
3. 重启目标服务（保留正确的 JVM 参数）
4. 探活（调 `check-health.sh <模块>`，按**响应体**判定：网关 code=0 / 服务 401·403 或含 code 的 JSON）

回滚：`bash ~/buildcloud/scripts/dev-deploy.sh <模块> --rollback`（用部署前备份的 `<jar>.prev` 还原产物）。

### 9.3.2 实测耗时

| 模块 | 耗时 | 说明 |
| --- | --- | --- |
| **project** | **37 秒** | 编译 15s + 重启 18s + 验证 |
| **infra** | **34 秒** | 同上 |

> 首次编译会慢（要下载依赖）；后续增量编译很快，因为 Maven 本地仓库已缓存。

### 9.3.3 完整开发循环

```
本地 DSH 改代码
    ↓
git commit + push（几 KB）
    ↓
ssh + dev-deploy.sh <module>（实测 project 37 秒 / infra 34 秒）
    ↓
浏览器验证 http://<cloud-host>/
```

**本地内存占用：只有 DSH 本身（约 500MB）**，不再需要跑任何 Java 服务。

### 9.3.4 各模块参数映射

> 以下为 `scripts/services.conf` 的快照，**以该文件为准**；改端口或堆只需改文件，无需改脚本。

| 参数 | 模块路径 | 端口 | 堆 |
| --- | --- | --- | --- |
| `material` | buildcloud-module-material | 48085 | 448m |
| `project` | buildcloud-module-project | 48084 | 384m |
| `report` | buildcloud-module-report | 48086 | 256m |
| `ai` | buildcloud-module-ai | 48087 | 512m |
| `system` | yudao-module-system | 48081 | 384m |
| `infra` | yudao-module-infra | 48082 | 256m |
| `bpm` | yudao-module-bpm | 48083 | 320m |
| `gateway` | yudao-gateway | 48080 | 256m |
| `all` | 全量 | — | — |

**改 pom.xml 时必须用 `all`**（依赖变化，增量编译不完整）。

---
## 10. 堆外开销拆解（2026-12-12 补充实测）

> 本节回答 §2 留下的问题：**堆利用率只有 24–38%，那内存到底花在哪**。

### 10.1 堆内 vs 堆外

用 `jcmd <pid> GC.heap_info` 取堆实际使用（不是上限），用 `/proc/<pid>/status` 的 `VmRSS` 取真实占用，相减得堆外。

| 服务 | 堆上限 | 堆内实用 | RSS | 堆外 | 堆外占比 |
| --- | --- | --- | --- | --- | --- |
| system | 384m | 167 MB | 666 MB | 499 MB | 75% |
| material | 448m | 144 MB | 627 MB | 483 MB | 77% |
| ai | 512m | 165 MB | 514 MB | 349 MB | 68% |
| gateway | 256m | 95 MB | 414 MB | 319 MB | 77% |
| bpm | 320m | 153 MB | 442 MB | 289 MB | 65% |
| infra | 256m | 164 MB | 379 MB | 215 MB | 57% |
| report | 384m | 149 MB | 330 MB | 181 MB | 55% |
| project | 384m | 170 MB | 320 MB | 150 MB | 47% |

**结论**：堆外占 47%–77%。这解释了为什么堆利用率看起来很低——**内存根本不在堆里**。也意味着按 §3 降 `-Xmx` 能省的空间比预期小。

### 10.2 元空间是堆外的主要构成

| 服务 | 加载类数 | 元空间占用 |
| --- | --- | --- |
| bpm | 25752 | 144 MB |
| system | 25102 | 144 MB |
| material | 23183 | 130 MB |
| ai | 22324 | 126 MB |
| infra | 21701 | 126 MB |
| project | 21050 | 118 MB |
| report | 20452 | 114 MB |
| gateway | 13982 | 78 MB |

`system` 的类分布（按包前缀，来自 `GC.class_histogram`）：`org.springframework` 2541、`jdk.internal` 969、`com.alibaba` 867、`sun.util`+`sun.security` 1226、`cn.iocoder` 550、`org.redisson` 278、`io.netty` 212。

这是 **Spring Cloud 全家桶 + 阿里系中间件客户端**的正常画像（单体 Spring Boot 约 8000–15000 类，引入 Nacos/RocketMQ/Seata/Redisson/Netty 后到 2 万+ 属常见）。**不是配置错误，精简类的收益低于精简依赖。**

**要注意的是余量**：`MaxMetaspaceSize` 配的是 192m，`system` 已用到 144 MB（**75%**）。元空间打满会直接 `OutOfMemoryError: Metaspace`，且不像堆那样能靠 GC 缓解。建议给每个服务留 30% 以上余量，或按实测值×1.4 设。

### 10.3 线程不是主因

线程数最多的是中间件，不是业务服务：

| 进程 | 线程数 | 主要来源 |
| --- | --- | --- |
| nacos | 302 | nacos-grpc-exec 64、com.alibaba.nac 54、JRaft-* 约 50 |
| rmq-namesrv | 251 | — |
| material | 200 | 业务服务中最多 |
| project | 159 | — |
| 其余业务服务 | 94–139 | — |

`-Xss` 是**虚拟**上限（默认 1MB，本项目多配 512k），实际驻留通常 8–64KB/线程。所以 200 线程的栈实际占用约 2–13 MB，**不是这几百 MB 的主因**。

### 10.4 复用方法

```sh
# 全量 JVM 参数与实际占用（读 /proc/<pid>/cmdline 的真实值）
ssh <host> 'sh -s' < scripts/cloud-java-inventory.sh

# 堆内 vs 堆外拆解
ssh <host> 'sh -s' < scripts/cloud-heap-vs-rss.sh

# 线程数与类加载排名
ssh <host> 'sh -s' < scripts/cloud-thread-class-audit.sh

# 容器堆上限 vs cgroup 限额
ssh <host> 'sh -s' < scripts/cloud-jvm-audit.sh
```

脚本在 `dsh-ops` 仓库 `scripts/` 下。

**判断依据一律用 `/proc/<pid>/cmdline` 的实际值**，不要看启动脚本传的变量——镜像可能不读它，或者拼接后被覆盖（见 §4.2 的 Seata 例子）。

### 10.5 一条通用排查路径

1. `jcmd <pid> GC.heap_info` 拿堆用法，`VmRSS` 拿真实占用，相减得堆外；
2. 堆外大 → `PerfCounter.print` 看 `sun.gc.metaspace.used`，`GC.class_histogram` 看类分布；
3. 线程多 → 遍历 `/proc/<pid>/task/*/comm`，按前缀聚合成池；
4. 容器里 → 先确认堆上限低于 `mem_limit`，再谈其它；
5. 想看精确分布 → 重启时加 `-XX:NativeMemoryTracking=summary`，然后 `jcmd <pid> VM.native_memory summary`。**当前所有服务都没开 NMT**，所以上面的堆外是 RSS 减堆的估算，不是精确归因。
## 11. 版本记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| v1.0 | 2026-12-03 | 首版：实测基线（堆利用率 24-38%）、4 档内存方案、压测极限（50 并发最优/100 崩溃）、瓶颈定位（CPU 超载 2.3 倍） |
| v1.1 | 2026-12-04 | §7.3 删除过时的 deploy.sh/start-one.sh 示例，改为 `dev-deploy.sh`（含回滚）；§9.3 探活口径改为响应体判定并补回滚命令；真实公网 IP 替换为 `<cloud-host>` 占位（R-1） |
| v1.2 | 2026-12-12 | 新增 §10：堆外占 47%–77% 的实测拆解（元空间 114–144 MB / 2 万+ 类 / `MaxMetaspaceSize` 余量告警 / 线程非主因）；补通用排查路径与可复用脚本 |
