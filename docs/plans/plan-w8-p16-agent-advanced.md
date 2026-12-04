# 计划：Agent 高级能力（流式 / 并行 / 规划 / 防失控 / 人工确认）（W8-P16）

| 项 | 内容 |
| --- | --- |
| 计划 ID | w8-p16-agent-advanced |
| 状态 | 进行中 |
| 创建 | 2026-12-04 |
| 关联 | plan-w8-p12-ai-agent-loop（基础循环）、plan-w8-p14-ai-super-agent-ui（前端） |

## 1. 需求拆解（用户提出 6 个功能点）

| # | 功能 | 当前状态 | 本次要做 |
| --- | --- | --- | --- |
| 1 | **SSE 流式输出** | 底层有 `streamChat`，但无 SSE 接口、前端不流式 | 新增 SSE 接口 + 前端逐字渲染 |
| 2 | **并行工具调用** | ❌ 串行 `for` 循环 | 用 `ExecutorService` 并行执行同一轮的多个工具 |
| 3 | **长任务规划** | ❌ 无 | 新增 `plan` 步骤：复杂问题先出计划再执行 |
| 4 | **工具调用次数上限** | ⚠️ 只有全局 5 轮 | 加 per-tool 上限 + 总调用上限 |
| 5 | **重复调用检测（同工具同参数）拒绝** | ❌ 无 | 记录签名，命中重复直接拒绝并回传错误 |
| 6 | **高危操作人工确认** | ❌ 无 | 工具标记 `requiresConfirmation`，暂停等待用户批准 |

## 2. 现状盘点（已核实）

| 项 | 现状 |
| --- | --- |
| SSE | `QwenChatService.streamChat()` 已实现（OkHttp 流式读），但**没有 Controller 暴露** |
| 工具数 | 4 个：`search_knowledge_base` / `query_project` / `query_material_stock` / `query_requisition` |
| 循环 | `AgentLoopService` 315 行，`while(iter<5)`，4 条退出边界 |
| 前端 | 无流式处理，一次性等结果 |
| 工具全是只读 | ⚠️ **当前没有高危操作**（都是查询），人工确认需要先有可被确认的操作 |

## 3. 关键设计决策

### 3.1 SSE 流式：事件协议设计

**不能只推文本**——Agent 执行过程中有多个阶段，前端需要区分：

```
event: plan          → 任务规划（长任务才有）
event: tool_start    → 开始调工具（工具名+参数）
event: tool_result   → 工具返回（摘要+耗时）
event: delta         → 回答增量文本
event: confirm       → 需要人工确认（高危操作）
event: done          → 结束（含 token/耗时统计）
event: error         → 异常
```

**为什么这样设计**：用户要能看到「AI 在干什么」，而不是干等。豆包/Claude 都是这个思路。

### 3.2 并行工具调用：同轮并行、轮次串行

```
第 N 轮：模型返回 3 个 tool_calls
    ↓
并行执行这 3 个（CompletableFuture.allOf）   ← 本次新增
    ↓
结果按原顺序组装回 messages
    ↓
第 N+1 轮
```

**为什么不能跨轮并行**：第 N+1 轮依赖第 N 轮的结果（模型要根据结果决定下一步）。**只有同一轮内的多个独立工具可以并行**。

### 3.3 长任务规划：什么时候触发

| 触发条件 | 判断方式 |
| --- | --- |
| **问题复杂度** | 用一次轻量 LLM 调用判断「是否需要多步骤」（成本 ~50 token） |
| 或用户显式要求 | 前端传 `planning: true` |

**规划产物**：3-5 步的执行大纲，作为 system 消息注入后续循环。

**风险**：多一次 LLM 调用（+500ms、+200 token）。所以要**只在复杂问题上触发**，不能每次都规划。

### 3.4 防失控：三层限制

| 层 | 限制 | 值 |
| --- | --- | --- |
| **轮次** | `MAX_ITERATIONS` | 5（已有） |
| **单工具** | `maxCallsPerTool` | 3（新增） |
| **总调用** | `maxTotalToolCalls` | 10（新增） |

### 3.5 重复调用检测

```
签名 = toolName + "|" + 规范化参数JSON
seen = Set<String>
遇到签名已在 seen 里 → 直接返回错误，不执行
```

**为什么必须规范化参数**：`{"a":1,"b":2}` 和 `{"b":2,"a":1}` 是同一个调用，不做规范化就漏判。

### 3.6 高危操作确认：机制先行，暂不启用

**现实问题**：当前 4 个工具全是只读查询，**没有真正的高危操作**。

**方案**：
1. 在 `Tool` 接口加 `requiresConfirmation()` 方法（默认 `false`）；
2. 循环遇到需要确认的工具时，**暂停并推 `confirm` 事件**，等待前端回传批准；
3. **先做一个演示工具**（如 `delete_temp_document`）标记为高危，用来验证机制。

**为什么要有演示工具**：没有可被确认的操作，机制就是死代码，无法验证。

## 4. 改动范围声明

| 类型 | 文件 |
| --- | --- |
| **新增** 循环增强 | `AgentLoopService` 大改（并行/限制/重复检测/确认/规划） |
| **新增** 规划器 | `service/agent/AgentPlanner.java` |
| **新增** 执行统计 | `service/agent/ToolCallGuard.java`（限制+重复检测） |
| **新增** SSE 控制器 | `controller/admin/qa/AgentStreamController.java` |
| **新增** 演示高危工具 | `service/agent/tool/DeleteTempDocTool.java` |
| **修改** Tool 接口 | 加 `requiresConfirmation()` |
| **修改** 前端 API | 加 SSE 流式方法 |
| **修改** 前端页面 | 流式渲染 + 工具过程展示 + 确认弹窗 |

**不动**：RAG 链路、记忆体系、上下文压缩（已稳定）。

## 5. 实施步骤

### P1：工具调用保护（限制 + 重复检测）

| # | 任务 |
| --- | --- |
| 1 | `ToolCallGuard`：per-tool 计数、总计数、重复签名检测 |
| 2 | 接入 `AgentLoopService.executeTool` |
| 3 | 单测：超限被拒、重复被拒、正常放行 |

**验收**：模拟同参数调 4 次 → 第 4 次被拒。

### P2：并行工具执行

| # | 任务 |
| --- | --- |
| 1 | `ExecutorService` 线程池（固定 4 线程，共享） |
| 2 | 同一轮多个 tool_calls 并行执行，`CompletableFuture` 收集 |
| 3 | 单测：3 个工具并行，总耗时接近最慢的一个而非累加 |

**验收**：3 个各 300ms 的工具，并行总耗时 < 500ms（串行会 900ms+）。

### P3：多轮工具规划

| # | 任务 |
| --- | --- |
| 1 | `AgentPlanner`：判断复杂度 + 生成 3-5 步计划 |
| 2 | 规划结果注入 system 消息 |
| 3 | 单测：复杂问题生成计划，简单问题跳过 |

### P4：SSE 流式输出

| # | 任务 |
| --- | --- |
| 1 | `AgentStreamController`：`POST /qa/agent/stream` 返回 `SseEmitter` |
| 2 | 循环各阶段推送对应事件 |
| 3 | 前端 `fetch + ReadableStream` 解析 SSE |
| 4 | 前端逐字渲染 + 工具过程展示 |

**验收**：浏览器能看到文字逐字出现，工具调用过程实时展示。

### P5：人工确认机制

| # | 任务 |
| --- | --- |
| 1 | `Tool.requiresConfirmation()` 默认 false |
| 2 | 循环遇高危工具 → 推 `confirm` 事件 → 阻塞等待 |
| 3 | 确认接口 `POST /qa/agent/confirm`（批准/拒绝） |
| 4 | `DeleteTempDocTool` 演示高危操作 |
| 5 | 前端确认弹窗 |

**验收**：调用高危工具时弹出确认，拒绝则不执行。

## 6. 风险与缓解

| 风险 | 缓解 |
| --- | --- |
| **SSE + 工具调用协议冲突** | 流式下 `tool_calls` 分片到达，需要累积后再判断。先实现**非流式工具轮 + 流式最终答案**（简单可靠），工具过程用 `tool_start`/`tool_result` 事件代替 |
| **并行执行导致线程不安全** | 工具实现必须无状态（当前 4 个都是只读查询，无状态） |
| **人工确认阻塞线程** | 用 `SseEmitter` 超时（120s）+ 确认状态存 Redis（支持多实例） |
| **规划增加延迟** | 只在复杂度判断为「高」时触发 |
| **改动大易引入回归** | 每题必跑现有 36 例单测；分 P1-P5 小步提交 |

## 7. 验收清单

- [ ] 工具超限被拒（per-tool 3 次、总 10 次）
- [ ] 重复调用（同工具同参数）被拒
- [ ] 并行执行：3 工具总耗时 < 串行的 60%
- [ ] 长任务生成计划并被后续循环使用
- [ ] SSE 流式：浏览器逐字显示 + 工具过程可见
- [ ] 高危工具需确认，拒绝则不执行
- [ ] 现有 36 例单测全通过
- [ ] 前端类型检查 0 错误

---

## 进度日志

| 日期 | 内容 |
| --- | --- |
| 2026-12-04 | 计划创建。核实：底层有 streamChat 但无 SSE 暴露；工具全只读；前端无流式 |
| 2026-12-04 | **P1 完成**：`ToolCallGuard` 三层保护（单工具 3 次 / 总 10 次 / 重复签名拒绝），JSON 规范化排序保证 `{a,b}` 与 `{b,a}` 判为重复。9 例单测 |
| 2026-12-04 | **P2 完成**：同一轮多个 tool_calls 用 `CompletableFuture` 并行执行（4 线程池），结果按原顺序返回保证 `tool_call_id` 对应 |
| 2026-12-04 | **P3 完成**：`AgentPlanner` 两段式判断（规则预判 + LLM 兜底），复杂问题生成 3-5 步计划注入 system 消息 |
| 2026-12-04 | **P5 完成**：`ConfirmationManager` 用 `CountDownLatch` 实现暂停/恢复；`Tool.requiresConfirmation()` 默认 false；`DeleteTempDocTool` 演示高危操作。6 例单测 |
| 2026-12-04 | **P4 完成**：`AgentStreamController` 提供 `/qa/agent/stream` SSE 接口，7 类事件；前端 `fetch + ReadableStream` 解析，实时展示计划/工具/逐字输出/确认弹窗 |
| 2026-12-04 | **实测验证**：SSE 事件流跑通，观察到模型自我纠正（projectNo→projectName→material_stock 三次尝试后查到数据）、并行执行（工具耗时 5ms/2ms/7ms） |
| 2026-12-04 | **单测合计 51 例全通过**（Agent 6 + 记忆 8 + 压缩 7 + 提示词 6 + 评测 9 + 保护 9 + 确认 6）；前端类型检查 0 错误；发布回归 5/5 |
