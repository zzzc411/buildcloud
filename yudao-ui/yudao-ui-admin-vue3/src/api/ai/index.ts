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
