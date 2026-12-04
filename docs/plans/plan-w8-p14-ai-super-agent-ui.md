# 计划：AI 助手 UI 改造为「超级智能体」（W8-P14）

| 项 | 内容 |
| --- | --- |
| 计划 ID | w8-p14-ai-super-agent-ui |
| 状态 | 进行中 |
| 创建 | 2026-12-04 |
| 关联 | plan-w8-p11-ai-qa-ui（初版）、plan-w8-p12-ai-agent-loop（Agent 能力） |

## 1. 问题清单

### 1.1 用户提出的两个问题

| # | 问题 | 现状 |
| --- | --- | --- |
| 1 | 左侧菜单叫「知识库问答」，想改成「超级智能体」 | 文案调整 |
| 2 | **会话记录没有落库到左侧栏目显示** | **真 bug，已定位** |

### 1.2 会话未显示的根因（已查证）

**后端正常**：`bc_ai_chat_session` 有 23 条记录，`bc_ai_chat_message` 消息完整，`prompt_version=v1` 正确落库。

**前端缺失**：`src/api/ai/index.ts` 里**没有会话相关 API**：

```
已有：askQuestion / getDocPage / uploadDoc / deleteDoc / checkAiHealth
缺失：getSessionList / getSessionMessages / askAgent（后端都有对应接口）
```

**表现**：页面用 `sessions = ref([])` 在内存里维护会话，`sessionSeq` 自增生成 id，刷新即丢；后端 23 条历史会话从未被读取。

### 1.3 UI 改造需求（参照豆包）

| 项 | 要求 |
| --- | --- |
| 左侧菜单 | 「知识库问答」→「超级智能体」 |
| 中央模式切换 | 加「知识库问答 / 智能体工作」双模式 |
| 左模式 | 走 `/qa/ask`（纯 RAG，快、便宜） |
| 右模式 | 走 `/qa/agent`（Agent 循环，能调工具） |
| 未实现的按钮 | **不加**（只改已有的） |

## 2. 改动范围声明

| 文件 | 改动 |
| --- | --- |
| `src/api/ai/index.ts` | **新增** 会话列表/历史消息/Agent 问答 三个 API + 类型 |
| `src/views/ai/qa/index.vue` | 重写为双模式 + 真实会话列表 |
| `sql/buildcloud/19-frontend-menu.sql` | 菜单名改「超级智能体」 |

**不动**：后端（接口已齐备）、其他页面。

## 3. 设计要点（参照豆包，务实取舍）

### 3.1 借鉴豆包的部分

| 豆包的设计 | 我们的实现 |
| --- | --- |
| 中央大标题「有什么我能帮你的吗？」 | 保留空状态居中布局 |
| 模式切换胶囊按钮（对话/工作） | 「知识库问答 / 智能体工作」 |
| 左侧最近会话列表（带时间） | 读真实 `getSessionList` |
| 输入框宽大、底部工具条 | 简化：不加文件/图片等未实现按钮 |
| 推荐问题 | 保留（点击直接发送） |

### 3.2 不照搬的部分（及原因）

| 豆包有 | 为什么不做 |
| --- | --- |
| 新任务、工作台、定时任务、插件、资料库 | **后端没有对应功能**，加了是假按钮 |
| PPT/图片/音乐/视频生成 | 未实现，不加 |
| 项目分组 | 无对应数据模型 |
| 用户头像/设置 | 复用基座用户体系，不重复造 |

## 4. 实施步骤

### P1 补前端 API（修复会话 bug）

- `getSessionList(limit)` → `GET /buildcloud-ai/qa/session/list`
- `getSessionMessages(sessionId, limit)` → `GET /buildcloud-ai/qa/session/messages`
- `askAgent(data)` → `POST /buildcloud-ai/qa/agent`（超时 120s）

### P2 页面改造

- 双模式状态 `mode: 'rag' | 'agent'`
- 会话列表从后端加载，切换会话拉历史消息
- 提问时按 mode 调不同接口
- Agent 模式额外展示工具调用明细

### P3 菜单改名 + 发布

## 5. 验收标准

| # | 验收项 | 验证方式 |
| --- | --- | --- |
| 1 | 左侧会话列表显示后端 23 条历史 |
| 2 | 刷新页面会话仍在 |
| 3 | 点历史会话能加载出消息 |
| 4 | 模式切换生效：RAG 模式不调工具，Agent 模式会调 |
| 5 | 菜单显示「超级智能体」 |
| 6 | `pnpm ts:check` 通过 |

---

## 进度日志

| 日期 | 内容 |
| --- | --- |
| 2026-12-04 | 计划创建。定位会话 bug 根因：前端无会话 API，后端数据正常（23 条） |
| 2026-12-04 | **P1-P3 完成**：补 getSessionList/getSessionMessages/askAgent 三个 API；页面重做为「超级智能体」双模式（RAG/Agent）；菜单改名；类型检查 0 错误；发布回归 5/5 |
| 2026-12-04 | **P4 追加（W8-P15）**：对话框左下角加入上传文件入口。新增 `/qa/attachment/parse` 临时解析接口（Tika，**不入知识库**），支持 pdf/word/txt/md/xlsx/pptx；附件文本拼入当次提问，8 万字超限截断至 8000 字。三格式实测通过（md 2219 字 / 大文件 20194→8000 截断 / pdf 872 字） |
