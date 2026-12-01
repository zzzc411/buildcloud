# 异步报表设计（异步导出 + 汇总看板）

> 归属计划：`docs/plans/plan-w6-consistency-report.md` Phase 3（异步导出 + 汇总看板）
> 对应 spec：§5.4（报表域）、§6.5（异步报表讲点）、§6.3（材料流水分片）
> 代码位置：`buildcloud-module-report/`（只依赖其它服务的 **api 包**，不直连任何别人的库）
> 本文所有性能/内存数字都来自可复现的**单测输出**（`ReportExcelStreamWriterMemoryTest`），
> 不是估算；压测级数字（并发 10 大任务、百万行）按 R-6 口径留给 W6 Phase 5 写入 `docs/testing/`。
>
> **W6-P4 定稿复核（数字出处补标）**：本文不属于"性能报告"，因此**不能作为任何对外性能数字的出处**（R-6 只认 `docs/testing/`）。
> 与数字有关的结论已就地标注出处：§3.2（10 万行流式写单测）、§9（验收对照），汇总见 §14「数字出处与口径」。
> 压测级结论（百万行导出、并发 10 大任务、内存曲线）**截至本定稿仍未取得**，见 §14 的未取得清单。

---

## 1. 为什么同步导出不行

"导出一张报表"听起来是读操作，实际上是一个**长任务**。同步实现（HTTP 请求里直接查库、拼 Excel、返回流）
在本项目的三个真实约束下必挂：

| 约束 | 同步导出的表现 | 根因 |
| --- | --- | --- |
| **数据量**：`bc_stock_log` 目标百万行级 | 请求 30 秒后网关超时（默认 60s，但 Tomcat 线程已被占住），用户看到 504，**而服务端还在继续跑** | 请求线程 = 执行线程，时长不可控 |
| **深翻页**：`LIMIT 1000000, 5000` | 越往后越慢，最后几页单页几十秒；MySQL 要在服务端丢弃前 100 万行 | OFFSET 是 O(offset) 的，深翻页天然退化 |
| **内存**：POI `XSSFWorkbook` 全内存对象树 | 100 万行 × N 列 = 千万级对象常驻堆，直接 OOM；OOM 发生在**导出请求线程**里，会连带影响同 JVM 的所有接口 | 全量物料化（materialize） |
| **可重试**：网络抖动/依赖慢查询 | 用户点第二次 → 两个任务同时跑 → 数据库被打两次，文件生成两份 | 无任务实体，无法去重、无法断点 |

同步导出的"补偿"通常是"限制导出行数上限（如 5 万行）"，本质是**把需求砍掉**。
本项目要的是"百万流水也能导"，所以必须异步化。

---

## 2. 整体方案

### 2.1 组件与职责

```
┌──────────────┐   POST /buildcloud-report/job/create      ┌─────────────────────────┐
│  管理端前端  │ ─────────────────────────────────────────► │ report-server           │
│              │   ← jobId（毫秒级返回，状态 0 WAITING）    │  ReportJobController    │
└──────────────┘                                            │  ReportJobServiceImpl   │
        ▲                                                   │   └ bc_report_job (表)  │
        │ 站内信（异步，旁路）                              └───────────┬─────────────┘
        │                                                                │ XXL-Job
┌───────┴──────┐         ┌──────────────────────┐                       │ 分片广播
│ system-server│ ◄────── │ ReportJobNotifier    │                       ▼
│ NotifyMessage│         └──────────────────────┘        ┌──────────────────────────────┐
└──────────────┘                                          │ ReportExportJob (XXL-Job)    │
                                                          │ ① 回收僵尸 ② 捞 WAITING      │
┌──────────────┐        ┌──────────────────────┐          │ ③ CAS 抢占 ④ 执行本分片      │
│ infra-server │ ◄───── │ ReportFileStorage    │ ◄────────┤ ReportExportExecutor         │
│ (MinIO/File) │        │  (FileApi RPC)       │          │  断点 → 流式写 → 上传 → 通知 │
└──────────────┘        └──────────────────────┘          └───────┬──────────────────────┘
                                                                  │ ReportDataSource
                                      ┌───────────────────────────┴──────────────┐
                                      ▼                                          ▼
                        ┌────────────────────────────┐            ┌────────────────────────────┐
                        │ project-server             │            │ material-server            │
                        │ ProjectReportApi (RPC)     │            │ MaterialReportApi (RPC)    │
                        │ bc_project_cost            │            │ bc_stock_log（4库8表分片） │
                        │ bc_contract_payment_record │            └────────────────────────────┘
                        └────────────────────────────┘
```

### 2.2 时序图（一次成功导出）

```
前端          report-server        XXL-Job调度中心      report执行器        project/material     infra(MinIO)   system(站内信)
 │  POST create   │                     │                    │                     │                 │              │
 ├───────────────►│ 落库 WAITING         │                    │                     │                 │              │
 │◄── jobId ──────┤                     │                    │                     │                 │              │
 │                │                     │  触发（分片广播）   │                     │                 │              │
 │                │                     ├───────────────────►│ ① 回收僵尸任务        │                 │              │
 │                │                     │                    │ ② 捞 WAITING(最多20) │                 │              │
 │                │                     │                    │ ③ CAS 0→1 (retry+1)  │                 │              │
 │                │                     │                    │ ④ 读 progress 断点   │                 │              │
 │                │                     │                    │ ⑤ 游标分批拉明细      │                 │              │
 │                │                     │                    ├─────────────────────►│ 5000 行/批       │              │
 │                │                     │                    │◄─────────────────────┤                 │              │
 │                │                     │                    │ ⑥ Fesod 流式写（行窗口100，超出落盘）    │              │
 │                │                     │                    │ ⑦ 上传 xlsx          │                 │              │
 │                │                     │                    ├─────────────────────────────────────►│              │
 │                │                     │                    │◄─────────────────────────────────────┤ fileUrl       │
 │                │                     │                    │ ⑧ CAS 1→2 DONE + file_url            │              │
 │                │                     │                    │ ⑨ 站内信（失败只记日志）              │              │
 │                │                     │                    ├─────────────────────────────────────────────────────►│
 │  GET /page     │                     │                    │                     │                 │              │
 ├───────────────►│ 返回 status=2 + fileUrl + progress        │                     │                 │              │
 │◄───────────────┤                     │                    │                     │                 │              │
```

### 2.3 失败路径（关键在"可重试 vs 终态"的判定）

```
执行器.exception
   │
   ├─ 不可重试（参数非法 1-103-010-003 / 类型不支持 / 汇总区间倒挂） ──► CAS 1→3 FAILED
   │
   ├─ 可重试（数据源 RPC 失败 / 上传失败 / 写文件失败 / 未知异常）
   │      │
   │      ├─ retry_count < maxRetryCount(3) ──► CAS 1→0 WAITING（下一轮调度自然重跑）
   │      └─ retry_count >= 3              ──► CAS 1→3 FAILED（fail_reason 写明次数用尽）
   │
   └─ 执行器进程被 kill（不会走到这里）──► 由下一轮 Job 的 recoverZombieJobs 兜底：
                                             status=1 且 update_time 超 30 分钟 → CAS 1→3 FAILED
```

---

## 3. 分片广播 + 流式写 + 对象存储 + 通知

### 3.1 分片策略（按项目切，不按行切）

XXL-Job 的「分片广播」语义：一次触发打到**所有**在线执行器实例，
`XxlJobHelper.getShardIndex()` ∈ `[0, shardTotal)` 各不相同，`shardTotal` = 实例数。

本实现的分片键是 **projectId**（与 `bc_stock_log` 的存储分片键一致，spec §6.3）：

```
某执行器负责的项目集 = { p | floorMod(p, shardTotal) == shardIndex }
```

选它是为了三个性质：

1. **完备且互斥**：项目集合本身就是完备集，按哈希切分既不会漏也不会重；
2. **下推有效**：每一批查询都带 `project_id`，`bc_stock_log`（ShardingSphere 4 库 8 表）
   能路由到单库单表，而不是广播到 32 片再归并；
3. **断点粒度天然确定**：断点记在"分片"上，而分片的含义是"项目集合"，重跑语义清晰。

> **当前实际走的数据源（与 Phase 2 分片的关系，必须说清）**：
> `MaterialReportSourceMapper` 是一个普通 `@Mapper`，SQL 里没有指定数据源，
> 因此跟基座 `dynamic-datasource` 的 primary（`master`）走 —— 即
> `ruoyi-vue-pro.bc_stock_log`（**主库单表**），并**不经过** Phase 2 的 ShardingSphere 数据源。
>
> 这不影响正确性，但有明确的性能含义：
> - 单表 + `(create_time, id)` 游标顺序扫描：**内存安全**（流式）、**延迟随表线性增长**；
> - 若将来把报表指向 ShardingSphere 数据源，因为每批查询都带 `project_id`（导出按项目分片、
>   汇总接口建议必传项目），**正好能路由到单库单表**，不会退化成 32 路 `UNION ALL` 广播。
>   （Phase 2 实测：**不带** `project_id` 的条件下 ShardingSphere 不报错，而是改写为
>   `pm_log_0..3 × bc_stock_log_0..7` 的 32 路 UNION ALL —— 这才是分片键强制下推的理由。）
>
> 这条留在设计里作为"下一阶段可做、本阶段不做"的明确开关点，而不是含糊的"已支持分片"。

### 3.2 流式写：为什么 EasyExcel/Fesod 比 POI 省内存

> 说明：基座已把 EasyExcel 迁移到 **Apache Fesod**（`org.apache.fesod:fesod-sheet:2.1.0-incubating`，
> EasyExcel 捐赠 Apache 之后的坐标/包名），API 与 EasyExcel 同源，本文中两者视为同一实现。

**真正决定内存的是"用不用行窗口"，不是库的品牌。**

| 实现 | 内存里放什么 | 100 万行时的堆占用 |
| --- | --- | --- |
| POI `XSSFWorkbook`（全内存） | 完整对象树：`Workbook → Sheet → Row → Cell`，全部常驻 | 千万级对象，**GB 级**，必 OOM |
| POI `SXSSFWorkbook` | 只保留 `rowAccessWindowSize` 行（默认 100），已写行**落盘为临时文件** | 与总行数**无关**，几十 MB |
| Fesod `inMemory(false)`（默认） | 同上：内部用 SXSSF 语义 + 临时文件 | 与总行数**无关** |

所以"EasyExcel 省内存"的准确表述是：**它把"选择流式"这件事做成了默认值**——
不用流式要显式 `inMemory(true)`，而 POI 原生默认就是全内存 `XSSFWorkbook`。

**但仅换库还不够**：若写成 `excelWriter.write(List<全量数据>, sheet)`，
Fesod 会把整个 list 挂在 `WriteSheet` 状态里直到 `finish()`，等于没有流式。
唯一正确写法是 **复用同一个 `WriteSheet` + 每批 `write(小 list)`**：

```java
excelWriter = FesodSheet.write(target)
        .excelType(ExcelTypeEnum.XLSX)
        .inMemory(Boolean.FALSE)      // 常规行使落磁盘临时文件
        .autoCloseStream(Boolean.FALSE)
        .build();
WriteSheet sheet = FesodSheet.writerSheet("报表").head(head).build();
List<?> batch = iterator.nextBatch();
while (batch != null) {
    excelWriter.write(toCells(batch), sheet);   // 每批 5000 行，写完即丢引用
    batch = iterator.nextBatch();
}
excelWriter.finish();
```

**实测（`ReportExcelStreamWriterMemoryTest`，10 万行 × 5 列；出处与口径见 §14）**：

```
[memory-test] rows=100000 bytes=3115003 heapGrowth=-71MB budget=120MB
```

10 万行写出 3.0MB xlsx，写完后（显式 GC 后）堆占用甚至比开始前更低——因为测试自身的
准备对象被回收。这验证了"堆占用与行数无关"，而不是"刚好没超过阈值"。

### 3.3 不深翻页：游标分页（keyset pagination）

```sql
-- 首页
SELECT ... FROM bc_project_cost WHERE deleted = 0 ORDER BY update_time ASC, id ASC LIMIT 5000;
-- 后续页（游标 = 上一页最后一行的 (update_time, id)）
SELECT ... WHERE deleted = 0 AND (update_time > #{lastTime}
                              OR (update_time = #{lastTime} AND id > #{lastId}))
ORDER BY update_time ASC, id ASC LIMIT 5000;
```

为什么游标是**二元组**：`datetime` 是秒级，同一秒多行；只用时间会漏行或重复行。
加主键后 `(update_time, id)` 唯一且可索引定位，与 OFFSET 无关，**第 200 页和第 1 页一样快**。

### 3.4 对象存储（MinIO）

经基座 `FileApi`（infra-server）上传，而不是报表模块自己 new MinioClient：

- 存储后端由 `yudao.storage.*` 决定（local/minio/s3/db 多实现），报表不该与某一种绑定；
- 返回的是基座口径的完整访问 URL，前后端与站内信可直接使用；
- 避免在两处维护 MinIO 凭据（R-1 风险面翻倍）。

目录约定 `report/{tenantId}/yyyyMM/{reportTypeCode}/{jobNo}.xlsx`：
按租户隔离（多租户下不混）、按月份分段（便于批量过期清理）、文件名用不可枚举的任务号。

**已知限制（如实记录）**：基座 `FileApi` 的 RPC 契约只有 `byte[]` 一种入参，
所以上传时整份 xlsx 会进一次堆（峰值 ≈ 文件大小，一次性）。
彻底解决需要给 `FileApi` 增加 `InputStream` 重载——那是改基座契约，
按 AGENTS R-2 需先记 ADR，本 Phase 不做。

### 3.5 站内信通知（旁路，绝不外抛）

| 情形 | 行为 |
| --- | --- |
| 无发起人（系统任务） | 不发，info 日志 |
| 模板编码未配置 | 不发，warn 日志 |
| RPC 返回 `code != 0` | warn 日志（含 code/msg），任务结论不变 |
| RPC 抛异常（system 未启动/超时） | catch，warn 日志，任务结论不变 |

**为什么绝不外抛**：文件已经在对象存储里，任务就该是 DONE。通知失败只说明"用户不知道文件好了"
（列表里能看到 DONE + 下载链接，可人工补发）。若把通知异常冒到执行器，
会把"文件已生成"变成"任务失败"，用户重试又会多生成一份文件——拿产出换通知，是明确错误的取舍。

---

## 4. 状态机、失败重试与断点

### 4.1 状态机（严格单向，全部 CAS）

```
WAITING(0) ──抢占(CAS, retry+1)──► RUNNING(1) ──成功──► DONE(2)
    ▲                                  │
    │                                  ├─可重试且未超限──► 回到 WAITING(0)
    │                                  └─不可重试/超限───► FAILED(3)
    └────────── 人工重试（FAILED→WAITING，清空断点） ──────────┘
```

**所有迁移都是 `UPDATE ... WHERE id=? AND status=<原状态>`**，靠影响行数判胜。

为什么不能用 `updateById(DO)`：它是无条件更新，两个执行器同时抢占时后写的覆盖先写的
——两边都以为自己抢到了，于是各写一份文件、各回填一次 `file_url`，**而且不报错**。
这种缺陷单机测试几乎测不出，一上多副本必现。

> ⚠️ 实现过程中被单测抓到的真实缺陷：`retryJob` 最初用 `updateById` 把 `progress` 置 null，
> 但 MyBatis-Plus 默认 `FieldStrategy.NOT_NULL`，**null 字段不会生成 `SET progress = NULL`**，
> 断点残留 → 人工重试后仍跳过"已完成"分片 → 导出新旧数据混杂。
> 修复：改成显式 `UPDATE ... SET progress = NULL, ...` 的 CAS 语句（`casRetryToWaiting`）。

### 4.2 重试计数口径（唯一口径，防止 off-by-one）

`retry_count` 在**抢占时 +1**（而不是失败后 +1）：执行器被 kill 时没有任何机会写"失败"，
只有抢占那一刻记账才能覆盖"执行器崩溃"这个最常见的重试场景。

因此 `retry_count` 的含义是「**已开始的执行次数**」，阈值 `maxRetryCount = 3` 表示
"最多执行 3 次（首次 + 2 次重试）"。第 3 次失败即 `FAILED`。

### 4.3 断点（分片进度）

`bc_report_job.progress` 存 JSON：

```json
{"shards":{"0":{"state":2,"rows":1000,"projectIds":[1,5,9]},
           "1":{"state":1,"rows":300,"projectIds":[2,6]}}}
```

- `state`：0 待执行 / 1 进行中 / 2 已完成；
- 重跑时 `shouldSkip(shardIndex)` 判断，**已完成分片直接跳过**；
- 状态**单向**：已 DONE 的分片拒绝被 `markRunning` / `markFailed` 回退
  （否则重跑会把成功的一片再导一遍，产生重复行）。

为什么是 JSON 而不是子表：分片总数是**运行期决定**的（= 执行器实例数，可能是 1/2/4），
建表时无法定型成 `progress_0..3` 四列；而子表会引入"主任务行与分片行"的事务边界问题，
对一份**可重建的派生数据**不值得。代价是 SQL 无法按分片过滤，但业务上不存在这种查询。

### 4.4 幂等的三层保证

| 层 | 机制 | 防的重复 |
| --- | --- | --- |
| 建任务 | 同人 + 同类型 + 同参数（SHA-256）+ 60 秒内已有 WAITING → 复用 | 用户连点两次 |
| 抢占 | CAS `WHERE status = 0` | 多个执行器同时处理同一任务 |
| 分片 | `progress` 里 DONE 标记 + `finishJob` 的 CAS `WHERE status = 1` | 重跑/重放重复生成文件 |

---

## 5. 三类汇总与看板

| 接口 | 口径 | 数据源（RPC） |
| --- | --- | --- |
| `GET /buildcloud-report/summary/project-cost` | 归集表累计金额；按成本类型 + 按项目 | project `bc_project_cost` |
| `GET /buildcloud-report/summary/material-consume` | **消耗口径**：扣减量取反、冲正单独统计、净消耗 = 扣减 - 冲回 | material `bc_stock_log`（biz_type 2/4） |
| `GET /buildcloud-report/summary/payment` | 收款 / 付款分别求和 + 净流入（可负） | project `bc_contract_payment_record` |
| `GET /buildcloud-report/dashboard` | 一次返回三类 + `costVsReceiptGap` 等指标 | 同上（同一快照） |

**精度口径**（最容易被审计挑战的一点）：全程 `BigDecimal`，**先按原始精度累加，最后一步才 `setScale(2, HALF_UP)`**。
若逐行先舍再累加，1000 行各 0.005 会得到 10.00 而不是 5.00（差一倍）。单测钉死了这条。

**符号口径**：材料流水 `quantity` 带符号（扣减为负、冲正为正）。报表统一转成"消耗为正"，
所以"按物料之和 == 全局净消耗"恒成立（单测断言）。
（若直接累加带符号 quantity，得到的是"库存净变动"，与消耗口径互为相反数——
两种口径混用是最常见的报表错。）

**跨服务数据获取方式（本 Phase 的决策）**：报表域**不直连** project/material 的库，
改为本 Phase 在对方 **api 包**里新增只读 RPC（`ProjectReportApi` / `MaterialReportApi`），
由对方 server 实现（`ProjectReportRpcController` / `MaterialReportRpcController`），
返回**游标分页的明细**，聚合在报表域完成。

对比两个方案后的取舍：

| | A. 对方算好 SUM 返回 | B. 对方返回明细，报表聚合（选中） |
| --- | --- | --- |
| 网络量 | 几行 | 多（分批） |
| 口径位置 | 散落在两个服务 | **只在报表域一处**，可单测 |
| 看板加维度 | 要双方改契约+发版 | 只改报表域 |
| 代价对冲 | — | 游标分页 + 单次上限 5000 + 只投影报表列 |

选 B 的理由：报表域的错（口径、取整、维度漏行）只该在报表域被修；
material 侧的分片拓扑（4 库 8 表）也不该泄漏进报表的 SQL——**报表根本不知道对方怎么分片**。

---

## 6. 线上问题怎么办

### 6.1 任务堆积（导出队列越来越长）

现象：`WAITING` 任务数持续增长，用户等待时间变长。

处置顺序（从轻到重）：

1. **横向扩执行器**：XXL-Job 路由策略「分片广播」会自动把 `shardTotal` 提高，新实例立刻分担；
2. **限流入口**：`create` 接口按用户/租户限 QPS（本 Phase 未做，属 W7 的网关层能力）；
3. **降级优先级**：把大报表（无项目条件、时间跨度 > 1 年）标记为低优先级，
   `listWaitingJobs` 按 `report_type + create_time` 分档，小任务先出（本 Phase 是纯 FIFO）；
4. **兜底**：`schedulerBatchLimit`（一次调度最多处理 20 个任务）防止单个执行器被压满。

**已识别的堆积根因（本 Phase 的架构局限）**：见 §7.1，当前实现"抢占任务 = 抢占整轮"，
真正的多分片并行需要把锁粒度下沉到分片。

### 6.2 任务永久 RUNNING（执行器被杀）

`recoverZombieJobs()` 每次调度先跑：`status = 1 且 update_time < now - 30min` → `FAILED`，
原因写"执行器心跳超时"。判据用 `update_time`（每次写进度都会刷新）而不是 `create_time`，
所以"真的没心跳"才会被回收。

### 6.3 文件过期清理

- 目录已按 `report/{tenantId}/yyyyMM/{type}/` 分段，运维可用对象存储的生命周期规则
  按前缀批量删（如保留 90 天）；
- `bc_report_job.file_url` 与文件不同生命周期：**任务行保留**（审计：谁在什么时候导了什么口径），
  只清理文件。此时 `file_url` 会变成"已过期"的链接——前端展示 DONE + 「文件已过期，请重新导出」，
  而不是 404 让用户困惑；
- 清理后不应自动把任务置为 FAILED（那会污染成功率统计）。

### 6.4 分片不均

按 `floorMod(projectId, shardTotal)` 切分时，若某些项目流水极多（大项目），会有一片特别慢
（木桶效应）。

- **短期**：`buildcloud.report.shard-project-limit`（默认 200）限制单片项目数，
  超出的项目顺延到下一轮（不影响正确性，只影响单片耗时）；
- **中期**：改为**按项目流水量加权**分片——先查一次各项目行数（`GROUP BY project_id`，
  走覆盖索引，秒级），再做贪心装箱（LPT）。
- **长期**：让数据源支持"按行区间切"（`id` 区间），彻底摆脱项目粒度。

### 6.5 数据源慢查询

- 每个汇总/导出查询都带 `project_id`（分片键）或时间范围，避免全表扫；
- RPC 侧强制 `limit <= 5000`（防止一次拉爆提供方堆）；
- 汇总接口是**同步**的，若某类汇总变慢会拖慢看板 → 缓解：看板数据允许 60 秒缓存（W7 可加）。

---

## 7. 已知限制与改进项（诚实清单）

### 7.1 分片并行度（最重要的局限）

当前"CAS 抢占任务"发生在**任务级**：`WAITING → RUNNING` 全局只成功一次，
只有抢到的那台执行器会执行**自己那一片**；其余执行器看到状态已是 RUNNING 就直接跳过。
结果是：**分片机制目前保证的是"幂等 + 断点"，而不是"多分片并行"**。

修复方向（按成本排序）：

1. 把锁粒度下沉到分片：`bc_report_job.progress` 里每个分片 CAS（或用 Redis 锁
   per `(jobId, shardIndex)`），任务级只做"是否全部完成"的收敛；
2. 或把"一个任务"拆成"一个任务 + N 个分片子任务行"（需要表结构变更）。

### 7.2 一个任务多文件

分片并行时每个分片各上传一个文件，而 `bc_report_job.file_url` 只有一列，
存的是最后完成分片的结果。生产级做法：`file_url` 改为 JSON 数组，
或由一个合并步骤用 SXSSF 的 `appendRow` 按序合并成一个大文件。
本 Phase 单机默认 `shardTotal=1`，所以**默认就是"一任务一文件"**。

### 7.3 上传整份进堆

见 §3.4，需要给基座 `FileApi` 加 `InputStream` 重载（需 ADR）。

### 7.4 本地验证方式（XXL-Job 未启用时）

`application-local.yaml` 里 `xxl.job.enabled=false`（默认），`@XxlJob` 方法不会被调度中心调用。
本 Phase 提供的等价入口：

```bash
# 1) 建任务
curl -X POST 'http://127.0.0.1:48086/admin-api/buildcloud-report/job/create' \
     -H 'Content-Type: application/json' -H 'Authorization: Bearer <token>' \
     -d '{"reportType":1,"queryParams":"{\"projectId\":1}"}'

# 2) 手动触发一次分片执行（等价于调度中心的一次分片广播）
curl -X POST 'http://127.0.0.1:48086/admin-api/buildcloud-report/job/trigger?id=1&shardIndex=0&shardTotal=1' \
     -H 'Authorization: Bearer <token>'

# 3) 查结果
curl 'http://127.0.0.1:48086/admin-api/buildcloud-report/job/get?jobNo=<jobNo>' -H 'Authorization: Bearer <token>'
```

---

## 8. 替代方案与取舍（面试口径）

> **W6-P4 定稿补齐**：原文只有"方案 → 结论 → 原因"三段式，缺"决策点 / 选了什么 / 替代方案 / 为什么不选"的四列对照，不符合 plan-w6 Phase 4 的验收口径。下面 §8.1 保留原表，§8.2 补齐按决策点组织的取舍表。

### 8.1 执行方案总览（原表）

| 方案 | 结论 | 原因 |
| --- | --- | --- |
| 同步导出 + 行数上限 | ✗ | 砍需求 |
| 异步 + 单机线程池（`@Async`） | △ | 简单，但重启丢任务、无分片、无法跨副本 |
| 异步 + MQ 削峰 | △ | 消息只能表达"投递了"，表达不了"导到第几片"；任务状态仍要落库 |
| 异步 + XXL-Job 分片广播（本方案） | ✓ | 任务表是事实来源，调度可重放；分片/断点/重试都有明确的落点 |
| 数据库 `SELECT INTO OUTFILE` / 存储过程 | ✗ | 跨服务不可用（数据在别人的库），且格式不可控 |
| Flink/Spark 离线导出 | ✗ | 千万行以下用不上，运维成本远超收益 |

### 8.2 决策点 × 替代方案 × 为什么不选

| 决策点 | 选了什么 | 替代方案 | 为什么不选 |
| --- | --- | --- | --- |
| 任务承载 | **DB 任务表 `bc_report_job` 为事实来源** | 内存队列 / Redis 队列存任务 | 重启即丢任务；且"导到第几片"这类状态必须落地才能断点续传（§4.3） |
| 状态迁移 | **全部 CAS（`WHERE id=? AND status=<原状态>`）** | `updateById(DO)` 无条件更新 | 双执行器并发抢占时后写覆盖先写，两边都以为抢到了、各写一份文件且**不报错**（§4.1） |
| 调度 | **XXL-Job 分片广播 + `@XxlJob`** | Spring `@Scheduled` 单机定时 | 多副本会重复触发；无分片号、无断点语义、无调度中心可视化 |
| 分片键 | **`project_id`（`floorMod(projectId, shardTotal)`）** | 按行/按 id 区间切 | 行区间与"按项目导出"的业务形态不符；且带 `project_id` 下推将来能命中存储分片（§3.1） |
| 分页 | **游标分页（keyset，`(update_time, id)` 二元组）** | `LIMIT offset, size` 深翻页 | OFFSET 是 O(offset)，第 200 页和第 1 页的成本差几个数量级（§3.3） |
| Excel 写入 | **Fesod `inMemory(false)` + 复用同一 `WriteSheet` 逐批 write** | POI `XSSFWorkbook` 全内存；或"换库但一次 `write(全量)`" | 前者百万行必 OOM；后者把整个 list 挂在 `WriteSheet` 状态里直到 `finish()`，等于没流式（§3.2） |
| 文件存储 | **基座 `FileApi`（infra-server）** | 报表模块自己 new `MinioClient` | 与存储实现（local/minio/s3/db）解耦；避免两处维护 MinIO 凭据（R-1 风险面翻倍）（§3.4） |
| 上传入参 | **现有 `byte[]` 契约（一次性进堆，已知局限）** | 给 `FileApi` 加 `InputStream` 重载 | 改基座契约，按 R-2 需先记 ADR，本 Phase 不做（§3.4/§7.3） |
| 通知 | **站内信，旁路、绝不外抛** | 通知失败让任务失败重试 | 文件已生成，重试会多生成一份文件——拿产出换通知是明确错误的取舍（§3.5） |
| 跨服务取数 | **对方 api 包新增只读 RPC，返回游标分页明细，报表侧聚合** | 对方算好 SUM 返回 | 口径会散落在两个服务；看板加维度要双方改契约发版；报表域不知道对方怎么分片（§5） |
| 重试计数 | **抢占时 +1（口径 = 已执行次数）** | 失败后 +1 | 执行器被 kill 时没机会写"失败"，只有抢占记账能覆盖最常见的重试场景（§4.2） |
| 断点存储 | **`progress` JSON 字段** | 子表（`progress_0..3` 或分片子任务表） | 分片总数是运行期决定的（= 执行器实例数），建表时无法定型；子表还引入主任务与分片行的事务边界问题（§4.3） |
| 建任务幂等 | **同人 + 同类型 + 同参数 SHA-256 + 60 秒内复用** | 不做去重 | 用户连点两次就会跑两个任务、生成两份文件（§4.4） |
| 精度口径 | **全程 `BigDecimal`，最后一步统一 `setScale(2, HALF_UP)`** | 逐行先舍再累加 | 1000 行各 0.005 会得到 10.00 而非 5.00，差一倍（§5） |

## 9. 验收对照

| 验收标准（plan-w6 Phase 3） | 落点 |
| --- | --- |
| 百万流水导出不 OOM | 结构性：Fesod `inMemory(false)` + 分批 5000 + 游标分页；单测实测 10 万行堆增长为负（`ReportExcelStreamWriterMemoryTest`）；**百万级压测截至 W6-P4 定稿未取得**（见 §14.1） |
| 失败重试幂等 | `ReportJobServiceImplTest`（可重试→WAITING / 不可重试→FAILED / 超阈值→FAILED）+ `ReportJobProgressTest`（断点单向幂等）+ `ReportExportExecutorIdempotencyTest`（重复执行不重复通知/上传） |
| 三类汇总数字与明细一致 | `ReportSummaryServiceImplTest`（汇总 == 明细之和、精度先加后舍、符号口径、方向拆分） |

---

## 10. 接口清单（运维/前端/联调用）

| 方法 | 路径 | 权限标识 | 说明 |
| --- | --- | --- | --- |
| POST | `/admin-api/buildcloud-report/job/create` | `report:job:create` | 建导出任务（立即返回 jobId，状态 0）；60 秒内同人同参数复用 |
| GET | `/admin-api/buildcloud-report/job/page` | `report:job:query` | 我的导出列表（**SQL 层按当前用户过滤**） |
| GET | `/admin-api/buildcloud-report/job/get?jobNo=` | `report:job:query` | 按任务号查详情（任务号含随机段，不可枚举） |
| POST | `/admin-api/buildcloud-report/job/retry?id=` | `report:job:create` | 人工重试（仅 FAILED 可重试；清空断点与重试计数） |
| POST | `/admin-api/buildcloud-report/job/trigger?id=&shardIndex=&shardTotal=` | `report:job:create` | 手动触发一次分片执行（XXL-Job 未启用时的等价入口） |
| GET | `/admin-api/buildcloud-report/summary/project-cost` | `report:summary:query` | 项目成本汇总 |
| GET | `/admin-api/buildcloud-report/summary/material-consume` | `report:summary:query` | 材料消耗汇总 |
| GET | `/admin-api/buildcloud-report/summary/payment` | `report:summary:query` | 收付款汇总 |
| GET | `/admin-api/buildcloud-report/summary/dashboard` | `report:summary:query` | 看板聚合（一次返回三类 + 指标） |

**RPC（服务间，内网，不挂 admin 鉴权）**：

| 提供方 | 路径 | 说明 |
| --- | --- | --- |
| buildcloud-project-server | `POST /rpc-api/buildcloud-project/report/project-cost/page` | 项目成本明细（游标分页） |
| buildcloud-project-server | `POST /rpc-api/buildcloud-project/report/payment/page` | 收付款明细（游标分页） |
| buildcloud-material-server | `POST /rpc-api/buildcloud-material/report/material-consume/page` | 材料消耗明细（游标分页） |

> 权限标识 `report:job:*` / `report:summary:query` 需在报表域菜单 SQL 中登记
> （本 Phase 未新增菜单 SQL：plan-w6 的改动声明未涵盖菜单，且菜单号段由 02-menu.sql 统管；
> 联调前若权限校验报 403，请确认这 4 个权限标识已入库）。

## 11. 错误码（1-103 段，spec §7.2）

| 码 | 含义 |
| --- | --- |
| `1_103_010_000` | 导出任务不存在 |
| `1_103_010_001` | 导出任务状态不允许该操作（如对非 FAILED 任务人工重试） |
| `1_103_010_002` | 不支持的报表类型 |
| `1_103_010_003` | 查询参数不合法（JSON 语法错误 / 时间格式错误） |
| `1_103_010_004` | 重试次数已用尽（人工介入） |
| `1_103_020_000` | 报表数据源调用失败（RPC `code != 0`） |
| `1_103_020_001` | 报表数据源返回空响应 / 连续空批异常 |
| `1_103_030_000` | 导出文件写入失败 |
| `1_103_030_001` | 导出文件上传失败 |
| `1_103_040_000` | 汇总查询时间区间不合法（开始晚于结束） |

## 12. 配置项（`buildcloud.report.*`）

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `batch-size` | 5000 | 每批行数（= 每次 RPC 拉取行数 = 每次写 Excel 的行数） |
| `max-retry-count` | 3 | **最多执行次数（含首次）**，不是"额外重试次数" |
| `shard-project-limit` | 200 | 单片最多项目数（控制单片耗时与文件大小） |
| `zombie-minutes` | 30 | RUNNING 超时回收阈值（心跳 = `update_time`） |
| `notify-template-code` | `report_export_done` | 站内信模板编码（需在 system 模块配置模板） |
| `scheduler-batch-limit` | 20 | 单次调度最多处理的任务数 |
| `temp-dir` | 空（`java.io.tmpdir`） | Fesod 临时文件目录，生产建议指向大数据盘 |

> 说明：`ReportJobProperties` 里另有 `shard-timeout-seconds` 字段，目前**只做配置占位、未被代码读取**
> （单片超时实际由 XXL-Job 调度中心的"任务超时"配置控制）。保留它是为了下一阶段在
> `ReportExportExecutor` 内部实现超时中断（用 `Future.get(timeout)` 包住分片执行），
> 这里如实标注"当前不生效"，避免运维误以为改它能中断长任务。

## 13. 生产配置清单（交给运维）

1. 调度中心 → 执行器管理 → 新建执行器 `AppName = buildcloud-report-server`；
2. 任务管理 → 新建：`JobHandler = reportExportJob`、**路由策略 = 分片广播**、
   阻塞处理策略 = 单机串行、Cron 建议每分钟或每 5 分钟一次；
3. 执行器参数留空（分片号由调度中心下发）；
4. `bc_report_job` 需先执行 `sql/buildcloud/15-report-job.sql`（幂等，可重复执行）；
5. 对象存储需在 infra 侧配置（`yudao.storage.*`），报表侧只依赖 `FileApi`；
6. 站内信模板 `report_export_done` 需在 system 侧建好，模板参数：`jobNo` / `reportType` / `totalRows` / `fileUrl`。


## 14. 数字出处与口径（W6-P4 定稿补齐）

> **为什么要有这一节**：本文属于设计文档，**不是** `docs/testing/` 下的报告，因此按 AGENTS R-6 它**不能充当对外性能数字的出处**。凡本文出现的数字，一律在这里说明"它证明了什么、不能证明什么"。

| 数字 | 出处 | 能证明什么 | 不能证明什么 |
| --- | --- | --- | --- |
| `rows=100000 bytes=3115003 heapGrowth=-71MB budget=120MB` | `ReportExcelStreamWriterMemoryTest` 单测输出（§3.2 原文） | **堆占用与行数无关**（10 万行写完后堆增长为负，说明准备对象被回收） | 不能证明"百万行导出不 OOM"——那是压测级结论，见下方未取得清单 |
| 每批 5000 行 / 行窗口 100 | 代码默认值 `buildcloud.report.batch-size=5000`、Fesod `inMemory(false)` 语义（§12） | 流式写的机制 | 不是吞吐数字 |
| `max-retry-count=3`「最多执行 3 次（含首次）」 | 代码默认值 + §4.2 口径定义 | 重试语义 | 不是失败率统计 |
| `shard-project-limit=200`、`zombie-minutes=30`、`scheduler-batch-limit=20` | 代码默认值（§12） | 配置口径 | 未经调优验证 |

### 14.1 压测级结论：截至本定稿**未取得**

| 项 | 状态 | 归属 |
| --- | --- | --- |
| 百万行导出不 OOM（含内存监控留档） | **未取得**（只有 10 万行单测） | spec §8.2 / W8 终版压测 |
| 并发 10 个大任务的任务完成率与内存平稳性 | **未取得** | spec §8.2 矩阵最后一行 |
| 多分片并行导出（当前 `shardTotal=1` 默认单机） | **未实现**（架构局限，见 §7.1） | W7+ |
| 报表数据源切到 Phase 2 分片数据源后的延迟 | **未取得**（当前走主库单表，见 §3.1） | 未立项 |

> **对外的正确说法**：本设计能讲的是"**结构性保证**——流式写 + 分批 5000 + 游标分页三者共同使内存占用与导出行数解耦（10 万行单测有证据）"，不是"百万行导出实测通过"。