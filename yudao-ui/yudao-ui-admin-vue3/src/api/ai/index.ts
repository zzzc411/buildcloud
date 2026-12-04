import request from '@/config/axios'

/**
 * AI 模块 API（W8-P11）
 *
 * 后端路径规则：`/buildcloud-ai/xxx`（AGENTS R-9，模块名不进 URL）
 */

/** 引用项 */
export interface QaReference {
  index: number
  chunkId: number
  docId: number
  chunkIndex: number
  score: number
  snippet: string
}

/** 检索概要 */
export interface QaRetrievalSummary {
  candidateCount: number
  usedCount: number
  topScore: number
  belowThreshold: boolean
  retrievalMs: number
}

/** 回答 */
export interface QaAnswerResp {
  content: string
  rejected: boolean
  rejectReason: string
  references: QaReference[]
  retrieval: QaRetrievalSummary
  latencyMs: number
  totalTokens: number
  model: string
}

/** 文档 */
export interface AiDocVO {
  id: number
  name: string
  fileType: string
  fileSize: number
  chunkCount: number
  charCount: number
  status: number
  failReason: string
  createTime: string
}

/**
 * 提问（纯 RAG 模式）
 *
 * 后端：POST /buildcloud-ai/qa/ask
 *
 * 注意超时：RAG 链路 = 嵌入(150ms) + 检索(30ms) + LLM(500-2000ms)，
 * 默认 10 秒可能不够，这里显式放宽到 60 秒。
 *
 * sessionId 传空则后端自动新建会话；传值则续聊（多轮记忆靠它）。
 */
export const askQuestion = async (data: {
  question: string
  docIds?: number[]
  sessionId?: number
}) => {
  return await request.post({
    url: '/buildcloud-ai/qa/ask',
    data,
    timeout: 60000
  })
}

/** 文档分页 */
export const getDocPage = async (params: any) => {
  return await request.get({ url: '/buildcloud-ai/doc/page', params })
}

/**
 * 上传文档
 *
 * 用 FormData 上传——向量化在服务端同步完成，
 * 大文件（如 79 页 PDF）可能要几分钟，所以超时给到 5 分钟。
 */
export const uploadDoc = async (file: File) => {
  const formData = new FormData()
  formData.append('file', file)
  return await request.upload({
    url: '/buildcloud-ai/doc/upload',
    data: formData,
    timeout: 300000
  })
}

/** 删除文档 */
export const deleteDoc = async (id: number) => {
  return await request.delete({ url: '/buildcloud-ai/doc/delete', params: { id } })
}

/** 健康检查（用于页面显示服务状态） */
export const checkAiHealth = async () => {
  return await request.get({ url: '/buildcloud-ai/health' })
}

// ============================================================
// 会话管理（W8-P14）
//
// 【为什么之前缺这三个方法】
//   W8-P11 做页面时只做了「单次问答」，会话是前端内存维护的假数据；
//   W8-P12 后端补齐了会话持久化（bc_ai_chat_session / message 有 23 条真实记录），
//   但前端一直没接——导致「刷新丢会话」「历史记录不显示」。
// ============================================================

/** 会话摘要 */
export interface ChatSessionVO {
  id: number
  sessionNo: string
  title: string
  messageCount: number
  totalTokens: number
  createTime: string
}

/** 会话消息 */
export interface ChatMessageVO {
  id: number
  role: string
  content: string
  rejected: boolean
  rejectReason: string
  latencyMs: number
  createTime: string
}

/** Agent 回答（带工具调用明细） */
export interface AgentAnswerResp {
  content: string
  sessionId: number
  traceId: string
  iterations: number
  toolInvocations: number
  toolCalls: Array<{
    toolName: string
    arguments: string
    result: string
    elapsedMs: number
  }>
  degraded: boolean
  latencyMs: number
  totalTokens: number
  promptVersion: string
  compressLevel: string
}

/** 我的会话列表（按时间倒序） */
export const getSessionList = async (limit = 20) => {
  return await request.get({
    url: '/buildcloud-ai/qa/session/list',
    params: { limit }
  })
}

/** 某会话的历史消息 */
export const getSessionMessages = async (sessionId: number, limit = 50) => {
  return await request.get({
    url: '/buildcloud-ai/qa/session/messages',
    params: { sessionId, limit }
  })
}

/**
 * Agent 智能问答
 *
 * 与 askQuestion 的区别：模型会自主选择工具（知识库/项目/库存/申领单）并可能多轮调用。
 * 超时给到 120 秒——多轮工具调用 + 上下文压缩可能比单轮慢很多。
 */
export const askAgent = async (data: {
  question: string
  sessionId?: number
  docIds?: number[]
}) => {
  return await request.post({
    url: '/buildcloud-ai/qa/agent',
    data,
    timeout: 120000
  })
}

/** 附件解析结果 */
export interface AttachmentRespVO {
  fileName: string
  charCount: number
  text: string
  truncated: boolean
  originalCharCount: number
  failReason: string
}

/**
 * 解析临时附件（W8-P15）
 *
 * 注意：这是**解析**不是**入库**——文件不会进知识库，只把文本返回给前端，
 * 由前端拼进当次提问的上下文（一次性使用）。
 *
 * 为什么要区分：用户传一份合同问「里面写了什么」是一次性需求，
 * 入知识库会污染正式规范、还要花向量化成本、且用户删不掉。
 */
export const parseAttachment = async (file: File) => {
  const formData = new FormData()
  formData.append('file', file)
  return await request.upload({
    url: '/buildcloud-ai/qa/attachment/parse',
    data: formData,
    timeout: 120000
  })
}

// ============================================================
// SSE 流式（W8-P16，P4）
//
// 【为什么不用 EventSource】
//   1. EventSource 只支持 GET，我们的问答是 POST（要传 question/sessionId）
//   2. EventSource 不能自定义 Header（带不了 Authorization）
//   所以用 fetch + ReadableStream 手动解析 SSE 帧。
// ============================================================

/** SSE 事件类型 */
export type AgentEventType =
  | 'plan'
  | 'tool_start'
  | 'tool_result'
  | 'confirm'
  | 'delta'
  | 'done'
  | 'error'

/** SSE 事件回调 */
export interface AgentStreamHandlers {
  onPlan?: (steps: string[]) => void
  onToolStart?: (toolName: string, args: string) => void
  onToolResult?: (toolName: string, result: string, elapsedMs: number) => void
  onConfirm?: (confirmationId: string, toolName: string, message: string) => void
  onDelta?: (text: string) => void
  onDone?: (result: any) => void
  onError?: (message: string) => void
}

/**
 * Agent 流式问答（SSE）
 *
 * @param data     请求体 { question, sessionId }
 * @param handlers 事件回调
 * @param signal   用于中途取消（AbortController）
 */
export const askAgentStream = async (
  data: { question: string; sessionId?: number },
  handlers: AgentStreamHandlers,
  signal?: AbortSignal
) => {
  // 拿 token 与租户（与 config/axios/service.ts 的拦截器同一套来源）
  const { getAccessToken, getTenantId } = await import('@/utils/auth')
  const tenantId = getTenantId() || '1'

  const resp = await fetch('/admin-api/buildcloud-ai/qa/agent/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${getAccessToken()}`,
      'tenant-id': String(tenantId || '1')
    },
    body: JSON.stringify(data),
    signal
  })

  if (!resp.ok || !resp.body) {
    handlers.onError?.(`HTTP ${resp.status}`)
    return
  }

  const reader = resp.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  // 逐块读，按 SSE 帧格式（\n\n 分隔）切分
  // eslint-disable-next-line no-constant-condition
  while (true) {
    const { done, value } = await reader.read()
    if (done) {
      break
    }
    buffer += decoder.decode(value, { stream: true })

    // SSE 帧以空行分隔
    let idx: number
    while ((idx = buffer.indexOf('\n\n')) >= 0) {
      const frame = buffer.slice(0, idx)
      buffer = buffer.slice(idx + 2)
      dispatchSseFrame(frame, handlers)
    }
  }
}

/** 解析单帧并分发 */function dispatchSseFrame(frame: string, handlers: AgentStreamHandlers) {
  let event = 'message'
  const dataLines: string[] = []

  for (const line of frame.split('\n')) {
    const t = line.trim()
    if (t.startsWith('event:')) {
      event = t.slice(6).trim()
    } else if (t.startsWith('data:')) {
      dataLines.push(t.slice(5).trim())
    }
  }
  if (dataLines.length === 0) {
    return
  }

  let payload: any
  try {
    payload = JSON.parse(dataLines.join('\n'))
  } catch {
    return
  }

  switch (event) {
    case 'plan':
      handlers.onPlan?.(payload.steps || [])
      break
    case 'tool_start':
      handlers.onToolStart?.(payload.toolName, payload.arguments)
      break
    case 'tool_result':
      handlers.onToolResult?.(payload.toolName, payload.result, payload.elapsedMs)
      break
    case 'confirm':
      handlers.onConfirm?.(payload.confirmationId, payload.toolName, payload.message)
      break
    case 'delta':
      handlers.onDelta?.(payload.text || '')
      break
    case 'done':
      handlers.onDone?.(payload)
      break
    case 'error':
      handlers.onError?.(payload.message || '未知错误')
      break
  }
}

/**
 * 提交高危操作确认
 *
 * @param confirmationId 确认编号（从 confirm 事件拿到）
 * @param approved       true=批准执行，false=拒绝
 */
export const submitConfirmation = async (confirmationId: string, approved: boolean) => {
  return await request.post({
    url: '/buildcloud-ai/qa/agent/confirm',
    params: { confirmationId, approved }
  })
}
