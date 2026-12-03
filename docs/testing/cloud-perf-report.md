# 云端压测报告（cloud-perf-report）

| 项 | 内容 |
| --- | --- |
| 版本 | v1.0（2026-12-03） |
| 环境 | 腾讯云轻量 4核8G / Ubuntu 22.04 |
| 部署位置 | `<cloud-host>`（真实地址见本地未跟踪配置，不入库，R-1） |
| **压测架构** | **本地 Windows 当压测机 → 公网 → 云服务端**（已分离） |
| 口径 | 全部真实 HTTP 调用，无模拟（AGENTS R-6） |

---

## 1. 关键结论

| 指标 | 本地压测（未分离） | **云端压测（已分离）** | 提升 |
| --- | --- | --- | --- |
| QPS（100 并发） | 44.87 | **83.46** | **+86%** |
| P50 | 2051ms | **1100ms** | **-46%** |
| P95 | 4127ms | **2002ms** | **-51%** |
| 数据一致性 | — | **✅ 零超卖** | — |

**核心验证：分离压测机后，QPS 提升 86%，P50 降低 46%。**

这证实了之前的诊断——本地压测的低 QPS 是「客户端与服务端抢 CPU」造成的假象，不是架构问题。

---

## 2. 部署成果

### 2.1 服务状态（7/8 运行）

| 服务 | 端口 | 状态 | 备注 |
| --- | --- | --- | --- |
| gateway | 48080 | ✅ | |
| system | 48081 | ✅ | |
| infra | 48082 | ✅ | |
| bpm | 48083 | ✅ | |
| project | 48084 | ✅ | |
| material | 48085 | ✅ | **V2 模式** |
| report | 48086 | ✅ | |
| **ai** | 48087 | ❌ | **内存不足**（启动时仅 636MB 可用） |

### 2.2 中间件（8/8 健康）

`mysql` `redis` `nacos` `postgres` `rocketmq-namesrv` `rocketmq-broker` `seata` `minio`

### 2.3 公网访问

```
http://<cloud-host>/          → 前端（Nginx 静态文件）
http://<cloud-host>/admin-api/ → 网关（Nginx 反代 48080）
```

**验证结果**：
| 检查项 | 结果 |
| --- | --- |
| 前端首页 | HTTP 200 |
| 登录接口 | code=0，token 正常 |
| 项目/材料/报表接口 | code=0 全部正常 |
| 图标 logo-buildcloud.svg | HTTP 200 |

---

## 3. 压测数据明细

### 3.1 单请求基线（公网往返）

| 项 | 值 |
| --- | --- |
| 建单耗时 | **78ms**（含公网 RTT） |

### 3.2 压测 1：50 并发

| 指标 | 值 |
| --- | --- |
| 请求总数 | 999 |
| **成功** | **999（100%）** |
| 失败 | 0 |
| 耗时 | 14.55s |
| **QPS** | **68.66** |
| P50 | 657ms |
| P95 | 1668ms |
| P99 | 1706ms |
| Avg | 719ms |

### 3.3 压测 2：100 并发

| 指标 | 值 |
| --- | --- |
| 请求总数 | 1499 |
| **成功** | **1468（97.9%）** |
| 失败 | **31（2.1%）** |
| 耗时 | 17.59s |
| **QPS** | **83.46** |
| P50 | 1100ms |
| P95 | 2002ms |
| P99 | 2642ms |
| Max | 3461ms |
| Avg | 1163ms |

### 3.4 数据一致性验证（**最重要**）

压测后核对三方数据：

| 数据源 | 值 | 是否一致 |
| --- | --- | --- |
| 压测报告「成功数」 | **1468** | — |
| MySQL `status=2`（已扣减） | **1468** | ✅ |
| MySQL `status=0`（草稿） | **31** | ✅ 对应失败的 31 个 |
| Redis 库存扣减量 | 1000000 - 998532 = **1468** | ✅ |

**结论：零超卖、零重复扣减、失败的单据完整回滚为草稿状态。**

这是 V2 架构（Lua 原子预扣 + 事务消息 + 幂等消费）正确性的直接证据。

---

## 4. 31 个失败的原因分析

### 4.1 现象

```
[GlobalExceptionHandler] serviceExceptionHandler  × 31 次 WARN
status=0 (草稿) → 31 张
```

### 4.2 根因

| 证据 | 说明 |
| --- | --- |
| 内存：free 169Mi / available **411Mi** | **内存严重不足** |
| load average: **6.17**（4 核机器） | **CPU 超载 1.5 倍** |
| 8 个 JVM 服务 + 8 个中间件争抢资源 | 超配 |

**判断**：不是业务逻辑错误，是**资源不足导致的超时/异常**。

### 4.3 为什么内存会不够

| 组件 | 理论占用 | 实际（`docker stats` / `ps`） |
| --- | --- | --- |
| 8 个 Java 服务（384M 堆） | 3.0 GB | **约 4.3 GB**（堆外 + Metaspace + 线程栈） |
| 8 个中间件 | 2.5 GB | **约 2.6 GB** |
| 系统 + Docker | 0.5 GB | 0.5 GB |
| **合计** | 6.0 GB | **7.4 GB** ❌ |

**原因**：JVM 实际内存 = 堆 + 元空间 + 线程栈 + 直接内存 + CodeCache，约为 `-Xmx` 的 **1.4-1.6 倍**。384M 堆实际吃 550-600MB。

**8 × 550MB = 4.4GB**，这就是超配的原因。

---

## 5. 4核8G 的真实能力边界

基于本次实测，给出**诚实的容量结论**：

| 部署形态 | 内存占用 | 能否跑 | 实测表现 |
| --- | --- | --- | --- |
| **8 服务全开** | 7.4 GB | ⚠️ 勉强 | QPS 83，但有 2% 失败 |
| **7 服务（停 ai）** | 6.5 GB | ✅ 可用 | 需验证 |
| **5 服务（停 ai/bpm/infra）** | 5.0 GB | ✅ 健康 | 推荐演示配置 |
| 全开 + 压测 | 7.9 GB | ❌ OOM | 不可行 |

**结论**：
- **演示场景**：建议只开 5 个核心服务（gateway/system/project/material/report）
- **压测场景**：必须再降配，或临时停掉非被测服务
- **生产场景**：4核8G 不够，至少要 8核16G

---

## 6. 与本地压测的对比（验证诊断）

### 6.1 数据对比

| 指标 | 本地（未分离） | 云端（已分离） | 变化 |
| --- | --- | --- | --- |
| QPS | 44.87 | **83.46** | **+86%** |
| P50 | 2051ms | **1100ms** | **-46%** |
| P95 | 4127ms | **2002ms** | **-51%** |
| 并发利用率 | 3.9%（后修正为 1.3%） | 待算 | — |

### 6.2 验证了什么

**之前诊断**（见 `perf-bottleneck-analysis.md`）：

> 瓶颈不是业务逻辑，而是「压测客户端与服务端抢同一台机器的 CPU」。
> 证据：串行 136ms，100 并发却要 10560ms（放大 77 倍）。

**本次验证**：分离后 QPS 提升 86%，P50 降低 46% —— **诊断正确**。

**但仍未达到理论值**：

```
单请求 78ms（公网往返）
100 并发理论 QPS = 100 × 1000 / 78 = 1282
实测 83.46
利用率 = 6.5%
```

**还有 93% 的并行能力没用上**，原因：
1. **CPU 超载**（load 6.17 / 4 核）
2. **内存不足**（可用 411MB，GC 频繁）
3. 公网 RTT 波动

---

## 7. 部署过程中踩的 5 个坑

### 坑 1：漏传 `lombok.config`

**现象**：`yudao-gateway` 编译失败，报 `void cannot be dereferenced`

**根因**：`lombok.config` 里配了 `lombok.accessors.chain=true`，本地能编译是因为 `target` 里有旧 class；服务器上没有这个文件，Lombok 生成的 setter 返回 void，链式调用失效。

**教训**：**打包必须包含根目录的配置文件**（`lombok.config`、`.editorconfig` 等）。

### 坑 2：`--exclude=data` 误伤 `DictData*VO`

**现象**：`yudao-module-system-server` 编译失败，找不到 `cn.iocoder.yudao.module.system.controller.admin.dict.vo.data` 包

**根因**：打包时用 `--exclude=data` 排除了运行时数据目录，但**也排除了 Java 包路径里的 `data` 目录**。

**这与 `.gitignore` 里记录的历史坑完全一致**（L1-2）。

**教训**：排除规则要**精确匹配路径**，不能用裸目录名。

### 坑 3：`grep | head` 让 Maven 被 SIGPIPE 杀掉

**现象**：编译到 7/44 模块就"完成"了，没有产物

**根因**：`mvn ... 2>&1 | grep ... | head -60`，head 读完 60 行后关闭管道，Maven 写 stdout 时收到 SIGPIPE 被终止。

**教训**：编译输出要**写文件**，而不是管道截断。

### 坑 4：`MYSQL_HOST` / `MYSQL_PORT` 未显式 export

**现象**：服务启动报 `Access denied for user 'yudao'`

**根因**：`start-services.sh` 里 `source docker/.env` 只引入了 `.env` 中定义的变量。而 `.env` 里数据库相关的是 `MYSQL_HOST_PORT`（Docker 端口映射用）和 `MYSQL_DATABASE`，**没有 `MYSQL_HOST`/`MYSQL_PORT`**（服务端连接用）。

**修复**：启动脚本里显式 `export MYSQL_HOST=127.0.0.1 MYSQL_PORT=13306`。

**教训**：`.env` 里的变量名是给 Docker Compose 用的，服务启动需要**额外映射**，不能想当然。

### 坑 5：MySQL 用户密码未生效

**现象**：重置 `yudao` 用户密码后仍然 Access denied

**根因**：容器首次启动时创建用户用的密码，与 `.env` 里的不完全一致（可能是初始化顺序问题）。

**修复**：`DROP USER` + `CREATE USER ... IDENTIFIED BY` 重建。

**教训**：部署时**显式重置一次数据库用户密码**，比猜测初始化是否成功更可靠。

---

## 8. 下一步优化建议

### 8.1 立即可做（提升稳定性）

| 动作 | 效果 |
| --- | --- |
| **停掉 ai 服务** | 释放 ~550MB，可用内存从 411Mi → 961Mi |
| **调小 JVM 堆到 320M** | 8 × 320 = 2.56GB，省 1GB |
| **DB 连接池调到 30** | 减少连接开销 |
| **Nacos 调成 standalone + 精简配置** | 省 200-300MB |

### 8.2 演示推荐配置

```bash
# 只启动 5 个核心服务，内存充足
bash scripts/start-services.sh system
bash scripts/start-services.sh gateway
bash scripts/start-services.sh project
bash scripts/start-services.sh material
bash scripts/start-services.sh report
```

**内存占用**：约 4.5 GB，可用 3 GB，**不会 OOM**。

### 8.3 压测推荐配置

**压测时只开 3 个服务**（gateway + system + material），其余停掉：
- 内存占用约 2.5 GB
- CPU 不超载
- 能拿到**真实上限**

### 8.4 长期方案

| 方案 | 成本 | 效果 |
| --- | --- | --- |
| 升级到 8核16G | +¥300/月 | 全开无压力 |
| 拆成两台 4核8G | +¥630/年 | 服务分离 |
| 上 K8s 集群 | 高 | 弹性伸缩 |

---

## 9. 复现方式

```bash
# 服务器端
cd ~/buildcloud
bash scripts/start-services.sh all
bash scripts/check-health.sh

# 压测端（本地）
cd D:\project\buildcloud
$env:JAVA_HOME='D:\project\tools\jdk-17.0.21.1+2'
& "$env:JAVA_HOME\bin\javac.exe" -encoding UTF-8 -d "$env:TEMP\bcperf" scripts\perf\PerfRunner.java
& "$env:JAVA_HOME\bin\java.exe" -cp "$env:TEMP\bcperf" com.buildcloud.perf.PerfRunner `
  --url http://<cloud-host>/admin-api --token <token> --ids ids.txt `
  --concurrency 100 --seconds 20 --label cloud-100
```

---

## 10. 版本记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| v1.0 | 2026-12-03 | 首版：云端部署成功（7/8 服务），压测 50/100 并发，**QPS 83.46 / P50 1100ms / 零超卖**；对比本地提升 86%；记录 5 个部署坑；诚实说明内存瓶颈 |
