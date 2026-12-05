# AGENTS.md — 人与智能体共同开发约束

> 本文件对**所有协作者一视同仁**：无论是人类开发者，还是参与本项目的任何 AI 智能体（编码助手/子代理/自动化脚本）。接受任务即视为接受本约束。
> 违反「红线」条款的产出不得合入 `main`。冲突裁决顺序：本文件 < [docs/spec/buildcloud-spec-v2.0.md](docs/spec/buildcloud-spec-v2.0.md) < 当前生效的开发计划。

## 1. 项目事实卡（先读这个再动手）

| 项 | 值 |
| --- | --- |
| 项目 | 筑云 BuildCloud — 建筑工程项目管理平台（微服务） |
| 本地开发工作区 | `D:\project\buildcloud`（路径不含空格；引用其他含空格路径时仍需引号包裹） |
| 远程仓库 | https://github.com/zzzc411/buildcloud.git （公开） |
| 基线 | yudao-cloud **master-jdk17** 分支（JDK 17 + Spring Boot 3.5），W2 裁剪引入 |
| 命名 | 包名 `com.buildcloud`（仅自研模块）；模块前缀 `buildcloud-`；业务表前缀 `bc_` |
| 服务拓扑 | 4 基座（gateway/system/infra/bpm）+ 4 自研（project(含合同)/material/report/ai） |
| 主分支 | `main` 必须始终**可编译、可启动、可演示** |
| 排期 | 8 周 + 1 缓冲；W1 = 2026-11-30；每周日打 tag `w{N}` |

## 2. 单一事实来源（文档纪律）

1. **范围与排期只看 spec**（`docs/spec/buildcloud-spec-v2.0.md`）。spec 变更必须升版本号 + §14 变更记录 + 旧版归档 `docs/archive/`，禁止原地静默修改；
2. 开工一个工作包前，先从 `docs/plans/_template.md` 创建计划并在 `docs/plans/00-overview.md` 登记；**计划只能细化、不能扩权**——发现需要新增/变更范围，停下来：记 ADR（`docs/decisions/`）或回 spec 升版本，经确认后再继续；以子智能体派发执行时，遵循 `docs/plans/_dispatch.md` 的派发规则与提示词模板；
3. 新建任何文档必须登记进 `docs/00-index.md`；文档命名 kebab-case；被取代的文档移入 `docs/archive/`，不删除；
4. 完成工作包 = 验收清单全勾 + 状态更新 + 进度日志最后一行写明结果。

## 3. 红线（违反即返工）

| # | 红线 |
| --- | --- |
| R-1 | **密钥/密码/内网 IP/真实云主机信息绝不提交**。仓库只允许模板配置（`*-template.yaml`、`${env:XXX}` 占位）与 `.example` 文件；真实值走本地未跟踪文件或环境变量。提交前对 diff 做密钥模式扫描。 |
| R-2 | **不改基座包名/坐标**（`cn.iocoder.yudao.*` 原样保留）。自研代码只进 `buildcloud-module-*`，包名 `com.buildcloud.*`。基座代码原则上只读；确需修基座，先记 ADR 说明理由与影响面。 |
| R-3 | **`main` 禁止 `push --force`、禁止改写已推送历史**；工作分支 rebase 自己的未推送分支除外。 |
| R-4 | **不可逆操作先问人**：删目录/删模块、改数据库结构、改 Nacos 公共配置、引入新重量级依赖（须 ADR）、公开新文档口径（README/简历表述）。 |
| R-5 | **编译不过、相关测试不过，不提交**。每次提交前：`mvn -q compile`（或对应模块）+ 受影响单测通过。 |
| R-6 | **测试数据/性能数字只能出自 `docs/testing/` 的报告**（含环境记录），禁止拍脑袋数字进入文档与 README。 |
| R-7 | **`git clone` 到全新目录编译必须作为「仓库完整性」标准动作**，每个里程碑做一次。本地工作区磁盘状态会系统性掩盖 `.gitignore` 误伤（W2 实证：裸 `data/` 规则漏掉基座 `DictData*VO` 四类，本地无感、干净 clone 直接编译失败）。 |
| R-8 | **自研模块 DO 一律 `extends TenantBaseDO`**（不是 `BaseDO`）——表有 `tenant_id` 时多租户插件只对 `TenantBaseDO` 生效，生成器不会替你判断，精修必检。 |
| R-9 | **自研 Controller 首段路径 = 服务标识**（如 `/buildcloud-project/project`，对照基座 `/system/dict-type`）。基座只自动加 `/admin-api`，模块名不进 URL；写错会导致直连通、经网关 404。 |
| R-10 | **每次写完代码必须走一遍 `code-reviewer` skill 评审再提交/进入下一阶段**。评审覆盖七个维度（正确性/可维护性/可读性/效率/安全/边界与错误处理/可测试性），Critical 项必须修完；主控合并前**独立再评审一次**。详见 `.agents/skills/code-reviewer/SKILL.md`。 |

## 4. 工程规范（与基座对齐）

- 分层与代码风格照基座：`controller / service / dal(mysql+dataobject) / api`（RPC 接口）、统一响应 `CommonResult`、分页 `PageResult`、BaseDO 六字段（`tenant_id/creator/create_time/updater/update_time/deleted`）；
- 错误码：自研模块用 `1-10x-xxx` 独立段位（project 1-100 / contract 1-101 / material 1-102 / report 1-103 / ai 1-104，见 spec §7.2），错误码常量集中管理，禁止魔法数字；
- 单测随代码走：核心链路（Lua 预扣、幂等消费、状态机、分片路由）必须有单测，放各模块 `src/test`，风格照基座；
- SQL 变更进 `sql/buildcloud/`（按域拆文件，可重复执行），菜单/字典初始化 SQL 同步维护；
- 日志/参数校验/Swagger 注解按基座约定，不另起炉灶。

## 5. Git 工作流

- 分支：`main`（可演示）+ `feature/{plan-id或主题}`（如 `feature/w5-lua-prededuct`）；
- 提交信息：`{type}: {一句话}`，type ∈ `feat / fix / refactor / test / docs / perf / chore`；一个提交只做一件事；
- 合入 `main` 前自检：编译 ✓ 测试 ✓ diff 无敏感信息 ✓ 文档已更新（若涉及）✓；
- 每周日（里程碑口径）打 tag `w{N}`，tag message 引用该周计划验收结论。

### 5.1 双端代码一致性（本地 ⇄ 云服务器）

> 背景：云服务器 `~/buildcloud` 曾长期**不是 git 仓库**（2026-12-03 才纳管），本地与云端靠手工拷贝同步，已出现「云端缺前端源码、产物与源码不一致」等问题。以下为强制规范。

**单一事实来源：GitHub `main` 分支。** 本地与云端都不是事实来源，任何一端都不是「最新版」。

| 端 | 路径 | 角色 |
| --- | --- | --- |
| 本地 | `D:\project\buildcloud` | 开发主环境，唯一允许发起提交的环境 |
| 云端 | `<user>@<cloud-host>:~/buildcloud` | 运行与联调环境，**只拉不推** |
| 远端 | https://github.com/zzzc411/buildcloud.git | **唯一事实来源** |

**铁律：**

1. **云端禁止 `git push`、禁止 `commit --amend`、禁止改写历史**。云端只做 `git pull`。所有提交从本地发起；
2. **动手前先 `git pull`**：无论在哪一端开始改代码，第一件事是拉取最新 `main`，避免基于过期代码开发；
3. **收工前必提交并推送**：本地改完立即 `commit + push`；云端若临时改了代码（调试用），必须当天回流到本地并提交，**云端工作区不得长期 dirty**；
4. **禁止用 `scp`/手工拷贝同步源码**。前后端的源码同步一律走 git；`scp` 只允许用于：
   - 构建产物（`frontend-dist/`）——因为产物不入库；
   - 日志、临时诊断脚本（用完即删，不得留在仓库内）；
5. **上传前先比对**：向云端部署前，用 `git status` + `git diff` 确认本地工作区状态干净或改动已在本次提交内，禁止「本地改了没提交就上传」；
6. **每次云端部署后回归**：至少验证 `curl` 关键接口返回 `code=0`（或 HTTP 200），并把结果写进当周计划的进度日志。

**前端特别约定：**

- 前端源码 `yudao-ui/yudao-ui-admin-vue3` **已入库（723 文件）**，云端必须通过 git 获取，不再接受「只有 `frontend-dist` 产物、没有源码」的状态；
- 云端构建产物目录 `frontend-dist/` 已被 `.gitignore` 排除，属于部署产物，**不得入库**；
- 前端改动验收口径：源码改动 + `pnpm build:prod` 产物更新 + 页面功能实测，三者齐全才算交付。

**前端构建与发布（强制流程）：**

1. **由智能体执行，不交给用户手敲**。用户只负责「看效果验证」，构建、发布、回归由主控在云端一条命令完成：

   ```bash
   ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/deploy-frontend.sh"
   ```

2. **禁止绕过脚本手工拼命令**。脚本已覆盖：拉代码 → 依赖检查 → 构建 → 产物自检 → 备份 → 发布 → 端到端回归。手工执行容易漏掉备份或回归，把坏产物直接留在线上；

3. **脚本失败即视为交付失败**，不得让用户去验证一个回归未通过的版本。失败时先用 `--rollback` 回滚，再排查；

4. **每次发布后向用户报告**以下三项，让用户可以直接照着实测：
   - 访问地址（`http://<cloud-host>/`）
   - 本次构建耗时与产物文件数
   - 回归结果（首页 / 主入口 JS / 登录接口 / SPA fallback 四项的 HTTP 状态）

5. **`.gitignore` 不得出现裸目录规则误伤源码目录**。已实证踩坑：裸 `build/` 导致前端 `build/vite/*.ts` 从未入库，本地能构建、云端 clone 后 `Module not found`。规则改动后用 `git check-ignore -v <关键文件>` 复核（同 R-7 的 `data/` 事故）。

### 5.2 云端开发标准流程（前后端通用）

> 面向所有协作者：以下流程是**唯一允许**的云端变更路径，跳过任一步都算违规。

**前端（改 UI / 页面 / 样式 / 文案）**

```bash
# ① 本地改完，先自检（类型错误不能带病上线）
cd yudao-ui/yudao-ui-admin-vue3 && pnpm ts:check

# ② 提交并推送
git add <改动文件> && git commit -m "feat(ui): ..." && git push origin main

# ③ 告诉主控「前端改完了」→ 主控执行：
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/deploy-frontend.sh"

# ④ 用户浏览器访问 http://<cloud-host>/ 验证
```

**后端（改 Java / SQL / 配置）**

```bash
# ① 本地编译 + 单测通过（R-5）后提交推送
git add <改动文件> && git commit -m "feat(xxx): ..." && git push origin main

# ② 主控在云端增量编译并重启对应服务（约 2-4 分钟）
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh material"

# ③ 脚本末尾自动跑 check-health.sh 并打印响应体判定；不过关会提示回滚命令
#    回滚：bash ~/buildcloud/scripts/dev-deploy.sh material --rollback
```

**脚本清单（唯一允许的云端操作入口，禁止手工拼 mvn/pkill/java 命令）：**

| 场景 | 命令 | 说明 |
| --- | --- | --- |
| 前端发布 | `scripts/deploy-frontend.sh` | 拉码→依赖→构建→自检→备份→发布→四项回归；`--rollback` 回滚上一版 |
| 后端单模块部署 | `scripts/dev-deploy.sh <模块>` | 拉码→增量编译→**备份旧 jar**→重启→探活；`--rollback` 用 `.jar.prev` 还原 |
| 后端全量（改 pom） | `scripts/dev-deploy.sh all` | 全量编译 + 按依赖顺序全量重启，约 10-12 分钟 |
| 服务开关 | `scripts/start-services.sh <服务> \| --stop \| --status \| --restart` | 只起停不编译，参数统一读 `services.conf` |
| 健康检查 | `scripts/check-health.sh [服务]` | 判定看响应体：网关要求 `code=0`；服务要求 401/403 或含 `code` 的 JSON |
| 服务器快照 | `scripts/diag-server.sh` | 内存/端口（含 127.0.0.1 vs 0.0.0.0）/Docker/JVM 参数/Swap/磁盘 |
| 绑定地址校正 | `scripts/fix-binding.sh` | 一次性事故修复：全量重启并核对 Nacos 注册 IP 与监听一致 |

**服务清单是唯一事实来源**：`scripts/services.conf`（名称 / 模块路径 / 端口 / 堆 / 探活路径 / 探活方式）。
新增模块或改端口**只改这一个文件**，`start-services.sh`、`dev-deploy.sh`、`check-health.sh`、`fix-binding.sh` 自动生效。
禁止在任何脚本里再写一份端口或 JVM 参数表。

**调试与诊断（后端改完不生效时按顺序排查）：**

```bash
# ① 全链路状态：谁没起来、谁 5xx
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/check-health.sh"

# ② 单个服务：日志尾巴（日志在 ~/buildcloud/logs/<服务>.out.log）
ssh <user>@<cloud-host> "tail -100 ~/buildcloud/logs/material.out.log"

# ③ 机器层面：内存是否爆、端口是否绑错、中间件是否活着
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/diag-server.sh"

# ④ 只重启不编译（判断是代码问题还是环境问题）
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/start-services.sh material"
```

**重启窗口的预期行为**：`dev-deploy.sh` 停旧进程到新端口就绪之间有一段空白（JVM 冷启动约 20-40 秒），这期间前端报 `503 Unable to find instance` 是正常的，等脚本自行探活通过即可，不要当成 bug 去改代码。

> ⚠️ **同名模块冲突**：基座 java 模块叫 `yudao-module-material`（是 `buildcloud-module-material` 的依赖库，**不是服务**）。
> 看到 `yudao-module-material-*` 出现在编译日志里很正常，但**任何时候都不要 `pkill -f yudao-module-material`**，
> 曾因此误杀基座进程。一律用 `dev-deploy.sh <服务名>` / `start-services.sh <服务名>` 操作。

**关键认知（务必理解，否则会做无效劳动）：**

| 认知 | 说明 |
| --- | --- |
| **push 不等于生效** | push 只更新 git。线上跑的是**构建产物**，必须再执行一次部署脚本才生效 |
| **云端不自动拉代码** | 云端只在部署脚本执行时 `git pull`，平时不会自己同步 |
| **产物不进 git** | `frontend-dist/` 与 `target/*.jar` 都是产物，改了源码不重新构建，线上不会有任何变化 |
| **一次构建只对应一个 commit** | 部署脚本输出里的版本号就是当前线上运行的那一版，出现问题时先看这个号 |

**并发改动保护：**

- **前端脚本**（`deploy-frontend.sh`）检测到工作区有未提交内容改动时**跳过 `git pull`**，用当前工作区代码构建（避免覆盖他人调试中的改动），并打印被跳过的文件；因此前端线上版本可能不等于 `origin/main`；
- **后端脚本**（`dev-deploy.sh`）相反：检测到脏工作区**直接中止**，必须显式加 `--no-pull` 才用当前工作区编译（并打印警告）。理由：后端产物是 jar，用脏工作区编译出的 jar 无法追溯对应哪个 commit；
- 出现「明明 push 了却没生效」时，先跑 `git -c core.fileMode=false status --short` 看云端是否有脏文件；
- 多人同时改动时，每次部署前由主控确认云端工作区干净（`frontend-dist/`、`logs/`、`*.prev` 除外）。

**云端环境基线**（详见 [docs/ops/cloud-devops-guide.md](docs/ops/cloud-devops-guide.md)）：

| 项 | 值 |
| --- | --- |
| 服务器 | 腾讯云 4C8G / Ubuntu 22.04（公网地址见本地未跟踪文件，不入库，R-1） |
| 登录 | `ssh <user>@<cloud-host>`（公钥认证，免密） |
| Node / pnpm | v24.14.0 / 10.34.9（2026-12-03 安装） |
| JDK / Maven | 17.0.21.1 / 3.6.3 |
| 内存约束 | 8G 总内存，**禁止同时起全部 8 个 Java 服务**；按 `middleware-limits.md` 分批 |

## 6. 智能体专项约定（人类可豁免，智能体必须遵守）

1. **先计划后动手**：接到的任务若尚无对应 `docs/plans/` 计划，先建计划（哪怕是半天的小计划）再写代码；
2. **改动范围声明**：开工时在计划/进度日志写明将触碰的模块与文件集合；实际触碰超出声明范围时，先更新声明再继续；
3. **不猜接口**：涉及基座能力（权限/工作流/文件/RPC）时，先读基座对应模块源码或官方文档，复用其模式；禁止凭记忆臆造基座 API；
4. **依赖保守**：不主动新增依赖；确需新增（含版本冲突解决）记 ADR，说明为何不用现有依赖；
5. **生成代码必须自查**：编译 + 相邻测试 + 与基座风格一致性；代码生成器产物要人工精修后才算交付；
6. **长任务留痕**：跨多轮的工作，每轮结束在当前计划的「进度日志」追加一行（做了什么/卡在哪/下一步），保证任何人接手不丢上下文；
7. **环境注意**：Windows + PowerShell（工作区 `D:\project\buildcloud` 路径无空格，引用其他含空格路径仍要引号）；**构建/运行基座需显式 JDK 17**（本机 PATH 默认为 JDK 21，Temurin 17 位于 `D:\project\tools\jdk-17.0.21.1+2`，Maven 构建前设 `JAVA_HOME` 指向它）；Docker Desktop 可用但 16G 内存——起全栈前先看 `docs/ops/middleware-limits.md`（W1 产出）中的资源限额，必要时分批启动；
8. **遇到阻塞**：连试两种合理方案仍不通，写清现象与尝试记录，标记计划状态为「阻塞」并求助，不要静默绕过或降低验收标准；
9. **派发前先读经验库**：`docs/ops/lessons-learned.md` 是实证踩坑清单（环境/基座/流程三类），派发 worker 时把相关条目（如 L1-1 Maven 引号、L2-2 TenantBaseDO、L2-5 探活口径）贴进上下文包，比只说「注意兼容性」有效；
10. **验收标准写成可执行命令**：不用「管理端可登录」，用「`POST /auth/login` 返回 `code=0` 且 `menus=28`」。命令化验收才能暴露「HTTP 200 + JSON body `code=401`」这类基座契约差异；
11. **写完代码必须自评审**：调用 `code-reviewer` skill 走完七个维度，Critical 修完再提交（R-10）。**汇报时必须写清 `Tests run / Skipped / Errors` 三个数字**——依赖中间件的集成测试会静默跳过，只看 `BUILD SUCCESS` 会拿到假绿（lessons L3-16）。

## 7. 沟通与口径（对外表述）

- 对外（README/简历/演示）口径遵循 spec §1.2：**基于开源基座二次开发，通用能力来自基座，业务域/高并发/AI/部署上线自研**；不装纯自研；
- 仓库是公开的：任何写进仓库的文字都可能被面试官看到——文档写专业话，草稿和 TODO 留在计划文件里，不留在代码注释里。
