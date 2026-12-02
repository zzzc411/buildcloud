# 前端与后端联调审查报告（2026-12-02）

> 审查人：lead（智能体）｜触发：用户要求「审查现在的前端问题和后端联调」
> 口径：本报告只记录**实测证据**，不含推测数字（AGENTS.md R-6）。
> 结论先行：**当前不存在可审查的「前后端联调」——前端自研页面数量为 0，后端接口无任何调用方。**

## 1. 审查环境

| 项 | 实测值 |
| --- | --- |
| 工作区 | `D:\project\buildcloud`，分支 `main` |
| 前端工程 | `yudao-ui/yudao-ui-admin-vue3`（Vue3 + Vite + Element Plus） |
| 后端服务端口 | gateway 48080 / project 48084 / material 48085 / report 48086 / ai 48087 |
| 中间件端口 | Redis 6379 **LISTEN**；MySQL 3306、Nacos 8848、ES 9200、PG 5432 **未监听** |
| 运行中的服务 | **0 个**（48080/48084/48085/48086/48087 全部未监听） |
| Docker 容器 | `docker ps` 返回空 |

## 2. 核心发现

### F-1【阻断】自研前端页面缺失，后端接口零调用方

实测事实：

- `yudao-ui/yudao-ui-admin-vue3/src/views/project`、`views/material`、`views/report`、
  `src/api/project`、`src/api/material` **均为空目录**（0 文件，已用 `[System.IO.Directory]::GetFiles`
  全递归与 `git status --untracked-files=all` 双重确认）；
- 其他 UI 工程（vben / vue2 / uniapp / mall-uniapp）中同样 0 个自研页面；
- `src/main.ts` 无任何自研模块注册。

对应后端已完成的 27 个 Controller（`/buildcloud-project/**`、`/buildcloud-material/**`、
`/buildcloud-report/**`、`/buildcloud-ai/**`）**在前端没有任何调用代码**。

### F-2【阻断】菜单 SQL 指向不存在的组件（点击即白屏/路由报错）

`sql/buildcloud/02-menu.sql:50` 声明：

```sql
(9001, '项目台账', '', 2, 1, 9000, 'project', 'ep:list',
 'project/project/index', 'Project', ...)
```

实测 `yudao-ui/yudao-ui-admin-vue3/src/views/project/project/index.vue` **不存在**。
基座动态路由按 `component` 路径 `import()` 该文件，路径不存在会抛
`Failed to resolve import`，表现为菜单可见但点击进入后崩页。

同时该菜单未声明 `/buildcloud-contract`(9010)、`/buildcloud-material`(9020)、
`/buildcloud-report`(9030)、`/buildcloud-ai`(9040) 下的任何子菜单，这四组目录当前是空壳。

### F-3【中】验收记录与事实不符，存在「四件套假绿」

`docs/plans/plan-w2-repo-skeleton.md` 的 Phase 4 验收行勾选为 `[x]`：

> 「生成器四件套完整产出且精修后编译/单测通过（……真实 API create/page/get 通过……）」

「四件套」按 spec §4.4 定义为 **Java + Vue + SQL + 单测**。但实测 Vue 产物为 0 文件，
且 `views/project/project/` 目录都不存在。即：**验收勾选只覆盖了 Java/SQL/单测，
Vue 那一件从未落地，却被一并勾为通过。**

这与 AGENTS.md R-6（数字只能出自报告）和 §6-11（汇报须写清 Tests run/Skipped/Errors）
属同类风险：勾选口径宽于实测口径。

### F-4【中】前端工程整体未被 git 跟踪

`git ls-files yudao-ui/yudao-ui-admin-vue3` 仅 1 个文件（README.md 的旧版）；
`src/` 下 **817 个文件全部是 `??` 未跟踪**。包含 `.env.local`、`.env.dev`、`.env.prod`
等环境文件（当前内容未发现真实密钥，`VITE_BASE_URL` 为 `localhost`，但 `.env.prod`
等文件里是否有真实值**未经逐文件扫描**，需按 R-1 复核后再决定入库策略）。

风险：`git clone` 到全新目录（R-7 标准动作）拿不到前端源码，管理端无法构建。

> 说明：`.agents/skills/` 与部分前端文件的未跟踪状态，与本轮新增的 `find-skills`
> 技能无关——该状态在本次操作前既已存在。

### F-5【低】后端全栈不可启动，联调无法进行

MySQL / Nacos 未运行，4 个自研服务 0 个在线。即使前端页面补齐，也无法完成真实联调，
只能做静态契约比对。

## 3. 未发现问题的部分

- 网关路由已正确配置 4 个自研服务（`application.yaml:80-86`，`grayLb://` + `/admin-api/buildcloud-*`），
  与 R-9（Controller 首段路径 = 服务标识）一致；
- 自研 Controller 路径规范、错误码段位、`TenantBaseDO` 等与 AGENTS.md 无冲突；
- 前端 `.env.local` 中 `VITE_API_URL=/admin-api`、`VITE_BASE_URL=http://localhost:48080`
  与网关端口一致，代理配置无问题。

## 4. 建议处置顺序

| 序 | 动作 | 出口标准（可执行） |
| --- | --- | --- |
| 1 | 补前端页面骨架：至少 `views/project/project/index.vue` + `api/project/project/index.ts` | 菜单 9001 点击可进入列表页，`GET /admin-api/buildcloud-project/project/page` 返回 `code=0` |
| 2 | 起中间件最小集（MySQL + Redis + Nacos）与 gateway/project 两服务 | 48080 监听，`POST /admin-api/system/auth/login` 返回 `code=0` |
| 3 | 修正 W2 Phase 4 验收写实口径 | 计划文件明确标注 Vue 一件未落地，或补齐后重新勾选 |
| 4 | 按 R-1 扫描前端环境文件后，决定 `yudao-ui-admin-vue3/src` 的入库策略 | `git ls-files` 可列出前端源码；`.env.*` 无真实密钥 |

## 5. 附：本次审查用到的技能

- `find-skills`（vercel-labs/skills）：已安装至 `.agents/skills/find-skills/`；
- `web-design-guidelines`（vercel-labs/agent-skills，933.7K 安装）：UI 规则审查，
  **建议在本项 F-1 页面补齐后再引入**——当前没有页面可审，装了也用不上。
