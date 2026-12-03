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
 * 提问
 *
 * 后端：POST /buildcloud-ai/qa/ask
 *
 * 注意超时：RAG 链路 = 嵌入(150ms) + 检索(30ms) + LLM(500-2000ms)，
 * 默认 10 秒可能不够，这里显式放宽到 60 秒。
 */
export const askQuestion = async (data: { question: string; docIds?: number[] }) => {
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
