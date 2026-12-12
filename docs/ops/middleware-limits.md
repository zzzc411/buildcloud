# 中间件内存限额与 16G 预算（W1 Phase 1）

> 对应计划：`docs/plans/plan-w1-infra-up.md` Phase 1；编排文件：`docker/middleware.yaml`
> 环境约束（spec D17）：本机 16GB 内存 + Docker Desktop（WSL2 后端）。起全栈前先看本文；必要时分批启动（AGENTS.md §6.7）。

## 1. 每容器内存限额表

限额以 `mem_limit` 写死在 `docker/middleware.yaml`（超限由内核 OOM kill，防止拖垮整机）。容器内 JVM 参数已同步压小（见下表），保证限额约束下不会出现「堆外内存吃光限额」的情况。

| # | 容器 | 镜像（tag） | mem_limit | JVM/进程内存控制 | 宿主端口（默认） |
| --- | --- | --- | --- | --- | --- |
| 1 | bc-mysql | `mysql:8.4` | 1500m | 无 JVM（mysqld 原生） | 13306 |
| 2 | bc-redis | `redis:7.4-alpine` | 256m | 无 JVM | 16379 |
| 3 | bc-nacos | `nacos/nacos-server:v3.0.3` | 1024m | JVM_XMS=XMX=512m，XMN=256m | 8848 / 9848 / 8080 |
| 4 | bc-rmq-namesrv | `apache/rocketmq:5.3.1` | 384m | JAVA_OPT_EXT -Xms/-Xmx 256m | 9876 |
| 5 | bc-rmq-broker | `apache/rocketmq:5.3.1` | 1024m | JAVA_OPT_EXT -Xms/-Xmx 512m，DirectMemory 128m | 10911 |
| 6 | bc-seata | `apache/seata-server:2.5.0.jdk17` | 768m | `JVM_XMX=512m` / `JVM_XMS=256m` / `MaxDirectMemorySize=256m` + file 存储 | 8091 / 7091 |
| 7 | bc-xxl-job-admin | `xuxueli/xxl-job-admin:2.4.0` | 768m | SB2 应用默认堆，限额兜底 | 9090 |
| 8 | bc-minio | `bitnamilegacy/minio:latest`（内置 MinIO 2025-05 归档版） | 512m | Go 进程，无需 JVM 参数；以 root 运行（卷权限，见说明） | 9000 / 9001 |
| 9 | bc-postgres | `pgvector/pgvector:0.8.7-pg17` | 512m | 原生 | 5432 |
| — | **默认组合计（1-9 共 9 容器，含 MinIO）** | | **6748m ≈ 6.6 GiB** | | |

说明：

- MinIO（第 8 行）镜像来源：官方分发已停（2026-11-25 实测 Docker Hub 404 / quay 401 / `dl.min.io` 410），改用 `bitnamilegacy/minio:latest`（Bitnami 归档镜像，S3 健康 200 实测通过），已默认纳入启动组；容器以 `user: "0:0"` 运行（数据卷由 Docker 创建为 root:root，镜像默认用户 1001 无写权限）。升级路径见 `deploy-local.md` §6。
- 上表为**硬上限合计**；实际稳态占用远低于上限（各容器按需增长）。实测值以 `docker stats` 为准，压测类数字一律出自 `docs/testing/`（AGENTS.md R-6），本文不记录实测性能数字。
- RocketMQ NameServer/Broker 的官方默认堆为 4G/8G，必须用 `JAVA_OPT_EXT` 压小后才能在限额内安全运行（已在 compose 中配置）。
- Nacos 采用基座官方编排同款 JVM 参数（512m 堆）；v3 单机模式够用。

## 2. 16G 总预算推导

| 预算项 | 预估占用 | 依据 |
| --- | --- | --- |
| Windows 11 + 常驻（含杀软等） | ~4 GB | 系统底噪 |
| IDE（IntelliJ IDEA）+ 浏览器 | ~4 GB | 开发必备 |
| Docker Desktop VM（WSL2；本机实测 `docker info` MemTotal ≈ 7.5 GiB，即 8 GB 配额；建议在 Docker Desktop → Settings → Resources 上调至 10 GB） | ≤10 GB | 容器 + compose 自身都在 VM 内 |
| **其中：中间件容器（本文限额合计）** | **默认组（含 MinIO）≤6.6 GiB** | 上表 |
| **其中：留给 Phase 2 的 8 个 Java 服务** | **~3.5 GB** | 每个服务 `-Xmx512m` 堆 + 元空间，基座网关/系统/基础设施 4 服务 + 自研骨架按需起 |
| Docker Desktop 本体（Windows 侧进程） | ~1-2 GB | VM 之外 |

结论：中间件全量（9 容器）硬上限 6.6 GiB，小于 8 GB VM 配额（本机实测），全量启动可行；但配额内余量偏紧，**建议在 Phase 2 服务并跑前把 VM 内存上调至 10 GB**（Settings → Resources）。同机跑 IDE + 浏览器 + 8 个 Java 服务时按 §3 分批。

## 5. 实测记录（环境观测，2026-11-25，`docker stats --no-stream`）

默认组 9 容器（含 MinIO）全部 healthy 后的稳态占用（非压测数字，仅资源预算核对；压测数字一律出自 `docs/testing/`）：

| 容器 | 实测占用 / 限额 | 占比 | 备注 |
| --- | --- | --- | --- |
| bc-minio | ~212 MiB / 512m | ~41% | bitnamilegacy 归档镜像，空桶阶段 |
| bc-nacos | ~760 MiB / 1024m | ~74% | 初版限额 768m 时占比 99%（v3 堆外内存大），已上调 |
| bc-rmq-broker | ~762 MiB / 1024m | ~74% | 堆 512m + 堆外 128m + 元空间 |
| bc-seata | ~258 MiB / 768m | ~34% | 2026-12-12 修堆参数后实测 |
| bc-xxl-job-admin | ~535 MiB / 768m | ~70% | SB2 应用，镜像自带 JVM 参数 |
| bc-mysql | ~442 MiB / 1500m | ~29% | 空库阶段 |
| bc-rmq-namesrv | ~187 MiB / 384m | ~49% | |
| bc-postgres | ~24 MiB / 512m | ~5% | 空库阶段 |
| bc-redis | ~8 MiB / 256m | ~3% | |
| **合计** | **~3.4 GiB 实际 / 6.6 GiB 上限** | | 实际占用远低于硬上限，预算成立 |

## 3. 分批启动建议

| 批次 | 内容 | 命令 | 适用场景 |
| --- | --- | --- | --- |
| 0 | 全量（默认组 9 容器，含 MinIO） | `docker/start-middleware.ps1` | 机器空闲、需要全部组件联调 |
| 1 | 基础层：mysql / redis / nacos | `docker/start-middleware.ps1 -CoreOnly` | 只做服务开发调试（Phase 2 主力场景，约 2.5 GiB 上限） |
| 2 | +MQ 层：rocketmq-namesrv / rocketmq-broker | `docker compose -f docker/middleware.yaml up -d rocketmq-namesrv rocketmq-broker` | 联调事务消息/延迟消息 |
| 3 | +辅助层：seata-server / xxl-job-admin / postgres | `docker compose -f docker/middleware.yaml up -d seata-server xxl-job-admin postgres` | 联调分布式事务、定时任务、AI 向量库 |

依赖关系已由 compose `depends_on` 保证（broker 等 namesrv healthy；xxl-job 等 mysql healthy），按批次追加启动不会因顺序报错。停止一律 `docker/stop-middleware.ps1`（保留数据卷）。

## 4. 调整指引

- **限额调整**：只改 `docker/middleware.yaml` 的 `mem_limit` 与对应 JVM 参数，并在本文表格同步登记；
- **端口调整**：改 `docker/.env` 的 `*_HOST_PORT`（不入库）；
- **镜像版本**：中间件版本必须与基座对齐（依据见 compose 头部注释与 `docs/ops/deploy-local.md` §版本依据），升级基座 BOM 时同步评估。

## 5. 已修复：bc-seata 堆上限超出容器限额（2026-12-12）

**症状**：宿主机 swap 持续换入换出（`vmstat` 的 si/so 长期非零），可用内存只剩 1.1 GiB。

**根因**：`seata-server` 段只设了 `mem_limit: 768m`，没有约束 JVM 堆。镜像 `/seata-setup.sh:139` 的默认值是：

```sh
-Xmx${JVM_XMX:="2048m"} -Xms${JVM_XMS:="2048m"} -XX:MaxDirectMemorySize=${JVM_MaxDirectMemorySize:=1024m}
```

堆上限 2048m 是容器限额的 2.7 倍，`MaxDirectMemorySize` 1024m 也超过限额。JVM 以为自己有 2 GiB，实际 cgroup 只给 768m，只能靠换页撑着。

**为什么之前以为已经约束了**：本文 §1 表格第 6 行写着「默认堆 ≤512m」，但那是预期，不是当时的实际值。表格与实现不一致，掩盖了问题。

**修复**：在 `seata-server` 段显式设置镜像真正读取的变量。

```yaml
JVM_XMX: "512m"
JVM_XMS: "256m"
JVM_MaxDirectMemorySize: "256m"
```

**注意变量名**：`JAVA_OPT` 和 `JAVA_OPT_EXT` 都无效。
- `JAVA_OPT` 会被拼在 `-Xmx2048m` 之前，被后面的默认值覆盖；
- `JAVA_OPT_EXT` 是 RocketMQ 镜像的变量名，Seata 不读。

**实测效果**：

| 指标 | 修复前 | 修复后 |
| --- | --- | --- |
| 堆上限 | 2048m | 512m |
| MaxDirectMemorySize | 1024m | 256m |
| 实际占用 | 681 MiB / 768m（88.6%） | 258 MiB / 768m（33.6%） |
| 宿主机可用内存 | 1102 MiB | 1514 MiB |

容器 `healthy`、`OOMKilled=false`、`restarts=0`。

**教训**：为容器化 JVM 设堆上限时，必须以**镜像启动脚本实际读取的变量名**为准，不能套用同类镜像的惯例；改完要 `cat /proc/1/cmdline` 确认生效，而不是看环境变量有没有传进去。