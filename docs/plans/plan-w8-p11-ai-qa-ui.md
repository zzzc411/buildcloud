# 计划：AI 问答（RAG）前后端贯通

| 项 | 内容 |
| --- | --- |
| 计划 ID | w8-p11-ai-qa-ui |
| 状态 | 进行中 |
| 开始 | 2026-12-03 |
| 关联 | spec §5.5（AI 助手域）、plan-sp-rag-optimization |

## 1. 背景与问题

云端 ai 服务已启动（48087，健康检查 `code=0`），但发现三个缺口：

| # | 缺口 | 影响 |
| --- | --- | --- |
| 1 | **AI 模块只有 HealthController，没有任何业务 REST 接口** | 前端无法调用 RAG |
| 2 | **PostgreSQL 向量库为空（0 chunks）** | 即使有接口也搜不到内容 |
| 3 | **前端 `ai/qa/index.vue` 不存在**（菜单里已声明） | 点菜单 404 |

`QaService`、`HybridRetriever`、`ContextAssembler` 等核心服务都已实现且有 127 例测试（见 `docs/testing/rag-optimization-report.md`），**只差「暴露给前端」这一层**。

## 2. 目标

让用户在浏览器里能：
1. 上传/选择知识库文档
2. 提问，看到带**引用溯源**的回答
3. 看到检索过程（命中了哪些段落、相似度多少）

## 3. 改动范围声明

| 类型 | 文件 |
| --- | --- |
| **新增** 后端 Controller | `buildcloud-module-ai/.../controller/admin/qa/QaController.java` |
| **新增** 后端 VO | `buildcloud-module-ai/.../controller/admin/qa/vo/QaAskReqVO.java`、`QaAskRespVO.java` |
| **新增** 后端 Controller（文档） | `buildcloud-module-ai/.../controller/admin/doc/DocController.java` |
| **新增** 前端页面 | `yudao-ui/.../src/views/ai/qa/index.vue` |
| **新增** 前端 API | `yudao-ui/.../src/api/ai/index.ts` |
| **新增** 初始化数据 | `sql/buildcloud/21-ai-seed-knowledge.sql`（在建工程知识库示例） |
| **修改** 菜单 SQL | `sql/buildcloud/19-frontend-menu.sql`（AI 菜单指向正确组件） |

**不改动**：`QaService`、`HybridRetriever` 等核心服务（已有测试覆盖）。

## 4. 实施步骤

### P1 后端：暴露 REST 接口

| 接口 | 方法 | 说明 |
| --- | --- | --- |
| `/buildcloud-ai/qa/ask` | POST | 提问，返回答案 + 引用 |
| `/buildcloud-ai/qa/stream` | POST | 流式回答（SSE） |
| `/buildcloud-ai/doc/page` | GET | 知识库文档分页 |
| `/buildcloud-ai/doc/create` | POST | 上传文档并向量化 |
| `/buildcloud-ai/doc/vectorize` | POST | 重新向量化 |

**验收**：`curl -X POST .../qa/ask -d '{"question":"..."}'` 返回 `code=0` 且 `data.content` 非空。

### P2 数据：导入知识库

用 `bc_ai_doc` + `DocumentVectorizeService` 导入 5 份示例文档（建筑工程规范摘要），生成约 50 个 chunk。

**验收**：`SELECT COUNT(*) FROM bc_ai_chunk` > 0。

### P3 前端：AI 问答页

| 区域 | 内容 |
| --- | --- |
| 左侧 | 会话列表（新建/切换） |
| 中间 | 对话区（用户问题 + AI 回答 + 引用卡片） |
| 右侧 | 检索详情（命中的 chunk + 相似度，可折叠） |

**设计要点**（对齐 `frontend-design` skill）：
- 不与系统其它页面冲突——延续 Element Plus 的克制风格
- 引用用「可点击的来源卡片」，不是纯文本
- 拒答时给出明确原因，不是空回复

**验收**：浏览器打开 `http://<host>/` → AI 助手 → 知识库问答，能提问并看到答案。

### P4 发布

用强制流程脚本：`bash ~/buildcloud/scripts/deploy-frontend.sh`

## 5. 取舍说明

| 决策 | 选择 | 理由 |
| --- | --- | --- |
| 流式 vs 一次性返回 | **先做一次性，流式留接口** | 流式要处理 SSE + 前端断线重连，先保证可用 |
| 文档上传 vs 预置知识库 | **预置 5 份示例** | 演示优先，上传功能接口留着 |
| 是否做 RAG 参数可视化 | **做（右侧面板）** | 这是本项目最有技术含量的部分，要让人看到 |

## 6. 验收清单

- [ ] AI Controller 编译通过，云端部署后 `/qa/ask` 返回 code=0
- [ ] 向量库有数据（chunk > 0）
- [ ] 前端页面可访问，能提问
- [ ] 回答带引用
- [ ] 菜单点击不 404
- [ ] `deploy-frontend.sh` 回归通过

---

## 进度日志

| 日期 | 内容 |
| --- | --- |
| 2026-12-03 | 计划创建。查明三个缺口：无 REST 接口、向量库空、前端页面缺失 |
| 2026-12-03 | **P1 完成**：新增 `QaController`（`/qa/ask`）+ `DocController`（分页/上传/删除）。首个坑：`DocumentVectorizeService` 双构造器 → Spring 报 `No default constructor found`，加 `@Autowired` 修复 |
| 2026-12-03 | **P2 完成**：发现向量表建在 `buildcloud` 库，而服务连的是 **`buildcloud_ai`** → 在正确库建表后导入成功（2 chunks） |
| 2026-12-03 | **P3 完成**：AI 问答页（三栏布局 / 引用卡 / 检索详情面板）。修复 12 处历史类型错误（ProjectVO 字段名、goBack、DICT_TYPE.PROJECT_TYPE 等） |
| 2026-12-03 | **P4 完成**：`deploy-frontend.sh` 发布成功，回归 5/5；公网问答实测 `code=0`、引用 2 个、耗时 651ms |
