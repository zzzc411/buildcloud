# 接口与前端页面健康检查报告（2026-12-04）

> 环境：云服务器 4C8G / Ubuntu 22.04，验证时间 2026-12-04 01:26 ~ 01:35（HTTP 响应时间）
> 统计口径：`curl` 单次请求耗时（毫秒），经 Nginx → 网关 → 目标服务全链路。
> 数据来源：`/tmp/api-result.tsv` 原始输出 + 浏览器逐菜单点击实测。

## 1. 服务运行状态

| 服务 | 端口 | 状态 |
| --- | --- | --- |
| nginx | 80 | 运行 |
| gateway | 48080 | 运行 |
| system | 48081 | 运行 |
| infra | 48082 | 运行 |
| project | 48084 | 运行 |
| material | 48085 | 运行 |
| ai | 48087 | 运行 |
| **report** | 48086 | **未启动** |
| **bpm** | 48083 | **未启动** |

当前可用内存 2257 MB，report/bpm 各需约 530 MB。

---

## 2. 接口响应时间总表

### 2.1 system 模块（28 个接口）

| 接口 | HTTP | code | 耗时(ms) |
| --- | --- | --- | --- |
| 用户分页 | 200 | 0 | 89 |
| 用户详情 | 200 | 0 | 29 |
| 用户精简列表 | 200 | 0 | 46 |
| 角色分页 | 200 | 0 | 27 |
| 角色精简列表 | 200 | 0 | 23 |
| 角色详情 | 200 | 0 | 17 |
| 菜单列表 | 200 | 0 | 107 |
| 菜单精简列表 | 200 | 0 | 46 |
| 部门列表 | 200 | 0 | 32 |
| 部门精简列表 | 200 | 0 | 26 |
| 岗位分页 | 200 | 0 | 78 |
| 字典类型分页 | 200 | 0 | 30 |
| 字典类型精简 | 200 | 0 | 49 |
| 字典数据精简 | 200 | 0 | 115 |
| 租户分页 | 200 | 0 | 26 |
| 租户精简列表 | 200 | 0 | 21 |
| 租户套餐 | 200 | 0 | 83 |
| 通知公告分页 | 200 | 0 | 76 |
| 登录日志分页 | 200 | 0 | 39 |
| 操作日志分页 | 200 | 0 | 115 |
| 站内信未读数 | 200 | 0 | 15 |
| 站内信分页 | 200 | 0 | 73 |
| 短信渠道分页 | 200 | 0 | 80 |
| 短信模板分页 | 200 | 0 | 118 |
| **邮箱账号分页** | 200 | **500** | **530** |
| OAuth客户端分页 | 200 | 0 | 68 |
| 社交客户端 | 200 | 0 | 56 |

**异常：邮箱账号分页 500**（见 §5.1）

### 2.2 infra 模块（10 个接口）

| 接口 | HTTP | code | 耗时(ms) | 备注 |
| --- | --- | --- | --- | --- |
| 配置分页 | 200 | 0 | **973** | 偏慢 |
| 文件配置分页 | 200 | 0 | 228 | |
| Redis监控 | 200 | 0 | 412 | |
| 访问日志分页 | 200 | 0 | 103 | |
| 错误日志分页 | 200 | 0 | 107 | |
| 文件分页 | 200 | 0 | 97 | |
| 代码生成表分页 | 200 | 0 | 87 | |
| 定时任务分页 | 200 | 404 | 1137 | 模块已裁剪 |
| 数据源配置分页 | 200 | 404 | 22 | 路径不存在 |
| MySQL监控 | 200 | 404 | 33 | 路径不存在 |

### 2.3 buildcloud-project 模块（7 个接口）

| 接口 | HTTP | code | 耗时(ms) |
| --- | --- | --- | --- |
| 项目分页 | 200 | 0 | 70 |
| **项目精简列表** | 200 | **404** | 39 |
| 合同分页 | 200 | 0 | 45 |
| **合同精简列表** | 200 | **404** | 11 |
| 付款计划分页 | 200 | 0 | 82 |
| 付款记录分页 | 200 | 0 | 101 |
| 健康检查 | 200 | 0 | 14 |

> 注：`simple-list` 后端确实未实现，前端也未调用，属探测项，非线上问题。

### 2.4 buildcloud-material 模块（7 个接口）

| 接口 | HTTP | code | 耗时(ms) |
| --- | --- | --- | --- |
| 物料分页 | 200 | 0 | 81 |
| 分类列表 | 200 | 0 | 60 |
| 供应商分页 | 200 | 0 | 46 |
| 库存分页 | 200 | 0 | 51 |
| 申领分页 | 200 | 0 | 47 |
| 健康检查 | 200 | 0 | 13 |

### 2.5 buildcloud-ai 模块

| 接口 | HTTP | code | 耗时(ms) |
| --- | --- | --- | --- |
| 健康检查 | 200 | 0 | 68 |

### 2.6 未启动服务

| 服务 | 接口 | code | 耗时(ms) |
| --- | --- | --- | --- |
| report | 报表汇总 | 503 | 3 |
| report | 健康检查 | 503 | 2 |
| bpm | 流程模型分页 | 503 | 3 |
| bpm | 流程分类列表 | 503 | 2 |
| bpm | 待办任务 | 503 | 3 |

> 503 = 网关找不到服务实例，非接口错误。

---

## 3. 前端页面逐菜单实测

使用浏览器真实点击左侧菜单，抓取每个页面的接口调用。

| 菜单 | 路由 | 接口数 | 结果 |
| --- | --- | --- | --- |
| 项目台账 | /buildcloud-project/project | 2 | ✅ 正常 |
| 合同管理 | /buildcloud-contract/contract | 2 | ✅ 正常 |
| **收付款计划** | /buildcloud-contract/payment-plan | 2 | ❌ 404 |
| 申领管理 | /buildcloud-material/requisition | 2 | ✅ 正常 |
| **库存查询** | /buildcloud-material/stock | 4 | ❌ 404 |
| 物料管理 | /buildcloud-material/material | 2 | ✅ 正常 |
| 供应商管理 | /buildcloud-material/supplier | 2 | ✅ 正常 |
| **物料分类** | /buildcloud-material/category | 2 | ❌ 404 |
| **报表看板** | /buildcloud-report/dashboard | 2 | ❌ 503 |
| 知识库问答 | /buildcloud-ai/qa | 2 | ✅ 正常 |

### 3.1 失败详情

| 页面 | 前端请求 URL | 后端实际路径 | 性质 |
| --- | --- | --- | --- |
| 收付款计划 | `/buildcloud-project/contract-payment-plan/page` | `/buildcloud-project/contract/payment-plan/page` | **路径写错** |
| 库存查询 | `/buildcloud-material/stock-log/page` | `/buildcloud-material/stock/stock-log/page` | **路径写错** |
| 物料分类 | `/buildcloud-material/material-category/list` | `/buildcloud-material/category/list` | **路径写错** |
| 报表看板 | `/buildcloud-report/report-job/page` | `/buildcloud-report/job/page` | **路径写错** + 服务未启动 |

响应时间：全部在 36~61 ms 区间，说明是**路径不匹配**而非性能问题。

---

## 4. 静态路径比对

用脚本扫描全部 `*Controller.java` 的 `@RequestMapping` + 方法注解，与前端 `url:` 字面量逐一比对：

- 后端接口总数：**494**
- 前端调用点：**338**
- 初版脚本报告不匹配 54 处 → 修正正则（支持 `@GetMapping({"/a","/b"})` 数组形式）后降到 **32 处**
- 已手工核实并修复 **4 处**

---

## 5. 已确认的真实缺陷

### 5.1 【严重】system_mail_account 表缺列导致 500

```
ERROR: Unknown column 'timeout' in 'field list'
SQL: SELECT ... ssl_enable, starttls_enable, timeout, ... FROM system_mail_account
```

数据库实际列（13 个）：`id, mail, username, password, host, port, ssl_enable, starttls_enable, creator, create_time, updater, update_time, deleted`

**缺失 `timeout` 列**，导致「邮箱账号」菜单打开即报系统异常，且耗时 530ms（异常重试）。

修复：需 `ALTER TABLE system_mail_account ADD COLUMN timeout int`，并同步 `sql/mysql/ruoyi-vue-pro.sql`。

### 5.2 【中】菜单指向不存在的页面组件

以下菜单的 `component` 对应的 `.vue` 文件不存在，点击会白屏或路由报错：

| 菜单 | 组件路径 | 状态 |
| --- | --- | --- |
| 代码生成 | `infra/codegen/index` | 目录不存在 |
| API 接口 | `infra/swagger/index` | 目录不存在 |
| 流程模型 | `bpm/model/index` | 目录不存在 |

### 5.3 【中】前端 API 路径错误（4 处，已修复）

见 §3.1。

### 5.4 【低】性能偏慢的接口

| 接口 | 耗时 | 说明 |
| --- | --- | --- |
| 定时任务分页 | 1137 ms | 因 404 走了异常路径，非真实性能 |
| 配置分页 | 973 ms | 值得关注，可能需加索引 |
| Redis 监控 | 412 ms | 需实时采集，可接受 |
| 邮箱账号分页 | 530 ms | 500 异常导致 |

---

## 6. 结论与建议

**总体**：已启动的 6 个服务中，除 **邮箱账号（500）** 外，其余接口功能正常。前端页面 10 个自研菜单中 **6 个正常、4 个失败**，失败原因全部是**前端 API 路径写错**（3 处）+ **报表服务未启动**（1 处）。

**优先级**：

1. 【高】补 `system_mail_account.timeout` 列 —— 10 分钟
2. 【高】前端 4 处路径修复已提交，需重新构建部署 —— 5 分钟
3. 【中】清理 3 个指向不存在组件的菜单 —— 需确认是否保留
4. 【中】启动 report / bpm 服务（内存允许）
5. 【低】排查配置分页 973ms

---

## 7. 修复记录（2026-12-04 01:45 复测）

### 7.1 已修复项

| # | 问题 | 根因 | 修复 | 验证 |
| --- | --- | --- | --- | --- |
| 1 | 邮箱账号 500 / 530ms | `system_mail_account` 缺 `timeout` 列 | 线上 `ALTER TABLE` 补列 + 种子 SQL 同步 | **code=0 / 55ms** |
| 2 | 收付款计划 404 | 前端调 `contract-payment-plan/page` | 改为 `contract/payment-plan/page` | code=0 / 75ms |
| 3 | 库存查询 404 | 前端调 `stock-log/page` | 改为 `stock/stock-log/page` | code=0 / 89ms |
| 4 | 物料分类 404 | 前端调 `material-category/list` | 改为 `category/list` | code=0 / 46ms |
| 5 | 物料分类删除 404 | 前端调 `material-category/delete` | 改为 `category/delete` | — |
| 6 | 报表看板 404 | 前端调 `report-job/page` | 改为 `report/job/page` | 路径已通，服务未启动故 503 |
| 7 | 库存对账 404 | 前端调 `stock-reconcile/trigger` | 改为 `stock/reconcile/trigger` | — |
| 8 | 申领删除 404 | 后端从未实现 `/requisition/delete`（申领单只能作废） | 改为 `cancelRequisition` → `/requisition/cancel`，按钮文案「删除」→「作废」 | code=0 / 182ms |
| 9 | 库存流水 code=1102120000 | 流水表按 `project_id` 分 32 片，前端未传分片键 | 未填项目 ID 时跳过请求并提示，填了才查询 | code=0 / 89ms |

### 7.2 复测结果（浏览器逐菜单点击，2026-12-04 01:45）

| 菜单 | 结果 | 最慢接口 |
| --- | --- | --- |
| 项目台账 | ✅ OK | 94 ms |
| 合同管理 | ✅ OK | 60 ms |
| 收付款计划 | ✅ OK（原 404） | 75 ms |
| 申领管理 | ✅ OK | 182 ms |
| 库存查询 | ✅ OK（原 404 + 1102120000） | 89 ms |
| 物料管理 | ✅ OK | 58 ms |
| 供应商管理 | ✅ OK | 63 ms |
| 物料分类 | ✅ OK（原 404） | 46 ms |
| 报表看板 | ⚠️ 503（路径已修复，仅服务未启动） | 60 ms |

**修复后：9 个自研菜单中 8 个完全正常，剩余 1 个仅因 report 服务未启动。**

### 7.3 仍未处理

| 项 | 说明 |
| --- | --- |
| report / bpm 未启动 | 服务未运行，需按内存预算启动 |
| 3 个菜单指向不存在组件 | 代码生成 `infra/codegen/index`、API 接口 `infra/swagger/index`、流程模型 `bpm/model/index`，对应目录已随模块裁剪删除，需确认是否保留菜单 |
| 配置分页 973ms | 性能问题，建议排查索引 |

---

## 8. 第二阶段处理（2026-12-04 01:50 ~ 02:05）

### 8.1 死链菜单已删除

以下 3 个菜单的组件目录已随模块裁剪删除，确认链路不再实现，采用**软删除**移除（`deleted=b'1'`，数据可追溯）：

| 菜单 id | 名称 | 失效组件 | 连带清理 |
| --- | --- | --- | --- |
| 19 | 代码生成 | `infra/codegen/index` | 5 个按钮权限（73-77） |
| 20 | API 接口 | `infra/swagger/index` | — |
| 156 | 流程模型 | `bpm/model/index` | 10 个按钮权限 |

合计处理 **18 条菜单记录 + 12 条 `system_role_menu` 授权**。脚本：[sql/buildcloud/19-remove-dead-menus.sql](../sql/buildcloud/19-remove-dead-menus.sql)（幂等，可重复执行）。

线上复核：剩余存活菜单 0、剩余角色授权 0。种子 SQL 已同步这 18 行标记。

### 8.2 索引排查结论

**「配置分页 973ms」不是索引问题**，已排除：

| 指标 | 实测值 |
| --- | --- |
| 表行数 | 59 |
| SQL 本身耗时 | 185 ms |
| 接口首次 | 961 ms |
| 接口后续 | 15-35 ms |

属 JVM 冷启动（类加载 + MyBatis 语句初始化）开销，**未做索引改动**。

**但发现一处真实索引缺陷**：`system_dict_data`（2062 行 / 453 种字典类型）只有主键索引，而字典查询固定按 `(dict_type, deleted)` 过滤并按 `sort` 排序：

| | type | rows | Extra |
| --- | --- | --- | --- |
| 加索引前 | ALL | 2062 | Using where; Using filesort |
| 加索引后 | ref | **3** | NULL |

新增 `idx_dict_type_deleted_sort (dict_type, deleted, sort)`。脚本：[sql/buildcloud/20-dict-data-index.sql](../sql/buildcloud/20-dict-data-index.sql)（带存在性判断，可重复执行）。

### 8.3 其余分页接口基准（预热后 5 次中位）

| 接口 | 中位耗时 | 数据量 |
| --- | --- | --- |
| 库存分页 | 18 ms | 1644 行 |
| 合同分页 | 19 ms | — |
| 物料分页 | 20 ms | — |
| 配置分页 | 20 ms | 59 行 |
| 申领分页 | 23 ms | 2996 行 |
| 访问日志分页 | 24 ms | 234 行 |
| 字典数据精简 | 44 ms | 2062 行 |
| 项目分页 | 48 ms | — |

均在 18-48 ms，无其他索引瓶颈。

### 8.4 report 服务已启动

| 项 | 值 |
| --- | --- |
| 启动耗时 | 21 秒（端口 48086 就绪） |
| 内存占用 | 496 MB RSS |
| JVM 参数 | `-Xms192m -Xmx384m -XX:MaxMetaspaceSize=192m -Xss512k` |
| Nacos 注册 | 正常（`buildcloud-report-server`） |

接口实测（预热后）：

| 接口 | 首次 | 预热后中位 |
| --- | --- | --- |
| 健康检查 | 291 ms | — |
| 任务分页 | 1019 ms | **39 ms** |
| 报表看板 | 767 ms | **124 ms** |
| 项目成本 | 52 ms | 40 ms |
| 物料消耗 | 122 ms | 48 ms |
| 付款汇总 | 68 ms | 39 ms |

### 8.5 最终回归：10/10 菜单全部正常

| 菜单 | 状态 | 最慢接口 |
| --- | --- | --- |
| 项目台账 | ✅ OK | 89 ms |
| 合同管理 | ✅ OK | 68 ms |
| 收付款计划 | ✅ OK | 77 ms |
| 申领管理 | ✅ OK | 120 ms |
| 库存查询 | ✅ OK | 90 ms |
| 物料管理 | ✅ OK | 68 ms |
| 供应商管理 | ✅ OK | 89 ms |
| 物料分类 | ✅ OK | 81 ms |
| 报表看板 | ✅ OK（服务已启动） | — |
| 知识库问答 | ✅ OK | 81 ms |

**所有自研菜单页面接口调用全部 `code=0`，无「系统异常」「请求地址不存在」提示。**

### 8.6 遗留

| 项 | 说明 |
| --- | --- |
| bpm 服务未启动 | 工作流程菜单相关接口仍 503；需约 530 MB，当前可用 1545 MB，可随时启动 |
| `scripts/services.conf` 缺失 | AGENTS.md §5.2 引用了该文件与 `start-services.sh`，但云端实际不存在，服务启停仍靠手工命令，建议后续补齐 |

---

## 9. BPM 工作流服务启用（2026-12-04 09:40 ~ 10:00）

### 9.1 启动失败的根因：环境变量未导出

`start-services.sh bpm` 报「120s 内端口未就绪」，日志真实原因是：

```
java.sql.SQLException: Access denied for user 'yudao'@<docker-gateway-ip>
```

根因：脚本只写了 `source docker/.env`，**没有 `set -a`**。source 仅把变量放进当前 shell，不导出到子进程，Java 进程里 `${MYSQL_PASSWORD}` 解析为空串。

已修复并提交（`start-services.sh` 中 `source docker/.env` 前后包 `set -a` / `set +a`）。该问题影响所有通过此脚本启动的服务。

### 9.2 一次查询误判的澄清

排查过程中曾判断「Flowable 一张表都没建」，实为**查询写法错误**：

```sql
-- 错误：库的 collation 大小写敏感，act_ 匹配不到 ACT_
table_name LIKE 'act\_%'   → 0

-- 正确
LOWER(table_name) LIKE 'act\_%'  → 39
```

实际 Flowable 的 **39 张 `ACT_*` 表全部存在**（`ACT_GE_PROPERTY` 中 `schema.version = 8.0.0.0`），`database-schema-update: true` 工作正常。真正缺的只有 8 张 `bpm_*` 业务表。

### 9.3 建表执行

按顺序执行三个脚本：

| 步骤 | 脚本 | 结果 |
| --- | --- | --- |
| 1 | `sql/mysql/bpm-2025-03-15.sql` | 8 张 `bpm_*` 业务表 |
| 2 | `sql/mysql/bpm-alter-2026-11-25.sql` | `bpm_process_definition_info` 补 7 列 |
| 3 | `sql/buildcloud/05-bpm-seed.sql` | 流程分类 + 用户组种子数据 |

建表后数据：

| 表 | 行数 |
| --- | --- |
| bpm_category | 4 |
| bpm_form | 0 |
| bpm_oa_leave | 0 |
| bpm_process_definition_info | 248 |
| bpm_process_expression | 2 |
| bpm_process_instance_copy | 0 |
| bpm_process_listener | 0 |
| bpm_user_group | 3 |

### 9.4 后端接口验证：14/14 通过

BPM 模块（预热后）：

| 接口 | code | 耗时 |
| --- | --- | --- |
| 流程分类 | 0 | 60 ms |
| 流程模型 | 0 | 20 ms |
| 流程定义 | 0 | 22 ms |
| 流程表单 | 0 | 27 ms |
| 用户分组 | 0 | 34 ms |
| 流程表达式 | 0 | 72 ms |
| 流程监听器 | 0 | 83 ms |
| 我的流程 | 0 | 29 ms |
| 待办任务 | 0 | 25 ms |
| 已办任务 | 0 | 21 ms |
| 抄送我的 | 0 | 35 ms |

自研审批接口（此前均返回 501 表结构未导入）：

| 接口 | 修复前 | 修复后 |
| --- | --- | --- |
| 项目审批状态 | 501 | 1100000000（接口存在，业务参数校验） |
| 合同审批状态 | 501 | 1101000000（接口存在） |
| 申领审批状态 | 501 | 400（接口存在，缺参数） |

> 注：这三个返回的是业务错误码（缺参数/单据不存在），不再是 501，说明 bpm 依赖已打通。

### 9.5 前端菜单验证：11/11 通过

浏览器逐菜单点击实测：

| 菜单 | 状态 | 最慢接口 |
| --- | --- | --- |
| 流程表单 | ✅ OK | 119 ms |
| 流程分类 | ✅ OK | 185 ms |
| 用户分组 | ✅ OK | 124 ms |
| 流程监听器 | ✅ OK | 61 ms |
| 流程表达式 | ✅ OK | 62 ms |
| 流程实例 | ✅ OK | 109 ms |
| 发起流程 | ✅ OK | 59 ms |
| 我的流程 | ✅ OK | 64 ms |
| 待办任务 | ✅ OK | 64 ms |
| 已办任务 | ✅ OK | 53 ms |
| 抄送我的 | ✅ OK | 61 ms |

「流程模型」菜单不存在，属预期——该菜单组件目录随模块裁剪已删除，在 §8.1 中已清理。

**全部工作流菜单接口调用 `code=0`，页面无「系统异常」「请求地址不存在」「表结构未导入」提示。**

### 9.6 自研 BPMN 部署与全链路打通（10:05 ~ 10:12）

**前置条件核对**（都已存在）：

| 依赖 | 数据 |
| --- | --- |
| 流程分类 | 9101 工程项目类 PROJECT / 9102 财务资金类 FINANCE / 9103 物资采购类 MATERIAL / 9104 综合行政类 ADMIN |
| 用户组 | 9201 项目经理组 / 9202 财务审批组 / 9203 材料管理组 |

**部署结果**：三条流程定义全部 **version=1、ACTIVE**：

| key | 名称 | 状态 |
| --- | --- | --- |
| project-approve | 立项审批 | ACTIVE |
| payment-approve | 进度款审批 | ACTIVE |
| requisition-approve | 材料申领审批 | ACTIVE |

**发起实例并验证待办生成**：

| 流程 | 实例 ID | 待办任务节点 |
| --- | --- | --- |
| 立项审批 | 852035a2… | 部门经理审批（managerApprove） |
| 进度款审批 | b0d6da6d… | 财务审批（financeApprove） |
| 材料申领审批 | bacf7f0d… | 材料会签审批（materialCoSign） |

前端验证（浏览器逐页）：

| 页面 | 显示 |
| --- | --- |
| 发起流程 | 3 个流程卡片（按分类分组，卡片布局非表格） |
| 我的流程 | 3 条，均「审批中」，含审批节点名 |
| 待办任务 | 3 条，对应三个审批节点 |

**踩坑记录：**

1. **`-Gateway` 参数不要再带 `/admin-api`**：脚本内部已拼前缀，传完整路径会变成 `admin-api/admin-api/...` 报 404；
2. **发起流程用 `processDefinitionId` 不是 `processDefinitionKey`**：传 key 会报「流程定义编号不能为空」；
3. **材料申领审批必须传 `approvers` 变量**：该流程是多人会签（`materialCoSign` 节点用 `${approvers}` 表达式），
   不传会报 `Unknown property used in expression: ${approvers}`。示例：
   `{"processDefinitionId":"...","variables":{"requisitionId":11492,"approvers":[1,100]}}`

**新增脚本**：[scripts/bpm-deploy-all.sh](../scripts/bpm-deploy-all.sh)
—— 上述三个 PowerShell 脚本的 bash 版，一条命令部署全部三条流程并复核，
口令走 `ADMIN_PASSWORD` 环境变量（R-1）。

### 9.7 演示数据现状

| 表 | 行数 | 说明 |
| --- | --- | --- |
| bc_project | 6 | 覆盖 4 种类型、4 种状态，id=8001 关联 2996 条申领 |
| bc_contract | 6 | 含收入/支出两方向 |
| bc_requisition | 2996 | 原有压测数据 |
| bc_material | 10 | 真实规格型号 |
| bc_supplier | 6 | 含停用状态 |
| 流程实例 | 3 | 三条链路各 1 个，均审批中 |
| 待办任务 | 3 | 对应三个审批节点 |
