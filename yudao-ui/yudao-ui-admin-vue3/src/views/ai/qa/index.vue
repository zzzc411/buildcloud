<template>
  <div class="ai-agent">
    <!-- ══════════ 左侧：会话栏 ══════════ -->
    <aside class="ai-agent__sidebar">
      <!-- 品牌区（对应豆包左上角） -->
      <div class="ai-agent__brand">
        <span class="ai-agent__brand-mark">筑</span>
        <span class="ai-agent__brand-text">超级智能体</span>
      </div>

      <button class="ai-agent__new" @click="startNewSession">
        <Icon icon="ep:edit-pen" :size="15" />
        <span>新对话</span>
      </button>

      <!-- 最近会话 -->
      <div class="ai-agent__section">
        <p class="ai-agent__section-label">最近</p>

        <div v-if="sessionLoading" class="ai-agent__hint">加载中…</div>
        <div v-else-if="sessions.length === 0" class="ai-agent__hint">还没有对话记录</div>

        <ul v-else class="ai-agent__session-list">
          <li
            v-for="s in sessions"
            :key="s.id"
            :class="['ai-agent__session', { 'is-active': s.id === activeSessionId }]"
            @click="switchSession(s)"
          >
            <Icon icon="ep:chat-dot-round" :size="14" class="ai-agent__session-icon" />
            <span class="ai-agent__session-title">{{ s.title }}</span>
            <span class="ai-agent__session-count">{{ s.messageCount }}</span>
          </li>
        </ul>
      </div>

      <!-- 底部：知识库入口（原「知识库问答」的位置，改为工具入口） -->
      <div class="ai-agent__footer">
        <button class="ai-agent__footer-btn" @click="docDialogVisible = true">
          <Icon icon="ep:files" :size="15" />
          <span>知识库</span>
          <span class="ai-agent__badge">{{ docTotal }}</span>
        </button>
      </div>
    </aside>

    <!-- ══════════ 中间：对话区 ══════════ -->
    <main class="ai-agent__main">
      <!-- 顶栏模式切换（对应豆包中间的胶囊） -->
      <header class="ai-agent__header">
        <div class="ai-agent__mode-switch">
          <button
            :class="['ai-agent__mode', { 'is-active': mode === 'rag' }]"
            @click="switchMode('rag')"
          >
            知识库问答
          </button>
          <button
            :class="['ai-agent__mode', { 'is-active': mode === 'agent' }]"
            @click="switchMode('agent')"
          >
            智能体工作
          </button>
        </div>

        <span class="ai-agent__mode-hint">{{ modeHint }}</span>
      </header>

      <!-- 消息区 -->
      <div ref="scrollRef" class="ai-agent__messages">
        <!-- 空状态：大标题 + 推荐问题（学豆包） -->
        <div v-if="messages.length === 0" class="ai-agent__welcome">
          <h1 class="ai-agent__welcome-title">有什么我能帮你的吗？</h1>
          <p class="ai-agent__welcome-sub">{{ welcomeSub }}</p>

          <div class="ai-agent__samples">
            <button
              v-for="q in currentSamples"
              :key="q"
              class="ai-agent__sample"
              @click="askDirectly(q)"
            >
              {{ q }}
            </button>
          </div>
        </div>

        <!-- 消息 -->
        <div
          v-for="(msg, idx) in messages"
          :key="idx"
          :class="['ai-agent__msg', `ai-agent__msg--${msg.role}`]"
        >
          <!-- 用户 -->
          <div v-if="msg.role === 'user'" class="ai-agent__bubble">
            {{ msg.content }}
          </div>

          <!-- 助手 -->
          <div v-else class="ai-agent__answer">
            <!-- 拒答 -->
            <div v-if="msg.rejected" class="ai-agent__reject">
              <Icon icon="ep:info-filled" :size="15" />
              <span>{{ msg.rejectReason || '没有找到相关内容' }}</span>
            </div>

            <template v-else>
              <div class="ai-agent__content" v-html="renderContent(msg.content)" /><span
                v-if="msg.streaming && msg.content"
                class="ai-agent__cursor"
              />

              <!-- RAG 模式：引用卡 -->
              <div v-if="msg.references && msg.references.length" class="ai-agent__refs">
                <p class="ai-agent__refs-label">出处</p>
                <div v-for="ref in msg.references" :key="ref.chunkId" class="ai-agent__ref">
                  <span class="ai-agent__ref-idx">{{ ref.index }}</span>
                  <span class="ai-agent__ref-text">{{ ref.snippet }}</span>
                  <span class="ai-agent__ref-score">{{ (ref.score ?? 0).toFixed(3) }}</span>
                </div>
              </div>

              <!-- Agent 模式：执行计划（长任务才有） -->
              <div v-if="msg.planSteps && msg.planSteps.length" class="ai-agent__plan">
                <p class="ai-agent__plan-label">
                  <Icon icon="ep:list" :size="13" />
                  执行计划（{{ msg.planSteps.length }} 步）
                </p>
                <ol class="ai-agent__plan-list">
                  <li v-for="(s, i) in msg.planSteps" :key="i">{{ s }}</li>
                </ol>
              </div>

              <!-- Agent 模式：工具调用链（W8-P17：可展开查看参数与返回内容） -->
              <div v-if="msg.toolCalls && msg.toolCalls.length" class="ai-agent__tools">
                <p class="ai-agent__tools-label" @click="msg.toolsCollapsed = !msg.toolsCollapsed">
                  <Icon
                    :icon="msg.toolsCollapsed ? 'ep:arrow-right' : 'ep:arrow-down'"
                    :size="12"
                  />
                  <Icon icon="ep:connection" :size="13" />
                  调用了 {{ msg.toolCalls.length }} 个工具
                </p>

                <div v-show="!msg.toolsCollapsed">
                  <div
                    v-for="(t, i) in msg.toolCalls"
                    :key="i"
                    :class="['ai-agent__tool', { 'is-open': t.expanded }]"
                  >
                    <!-- 工具头：点击展开/折叠 -->
                    <div class="ai-agent__tool-head" @click="t.expanded = !t.expanded">
                      <Icon
                        :icon="t.expanded ? 'ep:arrow-down' : 'ep:arrow-right'"
                        :size="11"
                        class="ai-agent__tool-caret"
                      />
                      <span class="ai-agent__tool-name">{{ toolLabel(t.toolName) }}</span>
                      <span class="ai-agent__tool-status">
                        <!-- 三态：执行中 / 成功 / 失败 -->
                        <template v-if="!t.result">
                          <span class="ai-agent__tool-running">执行中…</span>
                        </template>
                        <template v-else-if="isToolError(t.result)">
                          <span class="ai-agent__tool-fail">失败</span>
                          {{ t.elapsedMs }}ms
                        </template>
                        <template v-else>
                          <span class="ai-agent__tool-ok">✓</span>
                          {{ t.elapsedMs }}ms
                        </template>
                      </span>
                    </div>

                    <!-- 展开区：参数 + 返回内容 -->
                    <div v-show="t.expanded" class="ai-agent__tool-body">
                      <p class="ai-agent__tool-sub">参数</p>
                      <pre class="ai-agent__tool-code">{{ prettyJson(t.arguments) }}</pre>

                      <p class="ai-agent__tool-sub">
                        返回
                        <span v-if="!t.result" class="ai-agent__tool-running-inline">（等待中）</span>
                      </p>
                      <pre class="ai-agent__tool-code">{{ t.result || '执行中…' }}</pre>
                    </div>
                  </div>
                </div>
              </div>
            </template>

            <!-- 底部元信息 -->
            <div class="ai-agent__meta">
              <span>{{ msg.latencyMs }}ms</span>
              <span v-if="msg.totalTokens">· {{ msg.totalTokens }} tokens</span>
              <span v-if="mode === 'agent' && msg.iterations">· {{ msg.iterations }} 轮</span>
              <span v-if="msg.traceId" class="ai-agent__trace" :title="msg.traceId">
                · {{ msg.traceId.slice(0, 8) }}
              </span>
            </div>
          </div>
        </div>

        <!-- 加载中 -->
        <div v-if="asking" class="ai-agent__loading">
          <span class="ai-agent__dot" />
          <span class="ai-agent__dot" />
          <span class="ai-agent__dot" />
          <span>{{ mode === 'agent' ? '智能体正在思考…' : '正在检索知识库…' }}</span>
        </div>
      </div>

      <!-- 输入区（学豆包的宽大输入框） -->
      <footer class="ai-agent__composer">
        <!-- 附件预览（已选但未发送） -->
        <div v-if="attachment" class="ai-agent__attach-preview">
          <Icon icon="ep:document" :size="14" />
          <span class="ai-agent__attach-name">{{ attachment.fileName }}</span>
          <span class="ai-agent__attach-size">
            {{ attachment.charCount }} 字{{ attachment.truncated ? '（已截断）' : '' }}
          </span>
          <button class="ai-agent__attach-remove" title="移除附件" @click="attachment = null">
            <Icon icon="ep:close" :size="12" />
          </button>
        </div>

        <div class="ai-agent__input-wrap">
          <!-- 左下角：上传文件入口 -->
          <button
            class="ai-agent__attach-btn"
            :disabled="asking || attachmentLoading"
            title="上传文件（PDF / Word / TXT / MD），解析后随本次提问一起分析"
            @click="triggerFilePick"
          >
            <Icon :icon="attachmentLoading ? 'ep:loading' : 'ep:paperclip'" :size="17" />
          </button>
          <input
            ref="fileInputRef"
            type="file"
            accept=".pdf,.docx,.doc,.txt,.md,.xlsx,.pptx"
            style="display: none"
            @change="handleFileChange"
          />

          <textarea
            v-model="question"
            class="ai-agent__input"
            :disabled="asking"
            :placeholder="inputPlaceholder"
            rows="1"
            @keydown.enter.exact.prevent="handleAsk"
            @input="autoGrow"
          />
          <button
            class="ai-agent__send"
            :disabled="asking || !question.trim()"
            @click="handleAsk"
          >
            <Icon :icon="asking ? 'ep:loading' : 'ep:promotion'" :size="17" />
          </button>
        </div>
        <p class="ai-agent__composer-hint">
          {{ attachment ? '已附加文件，提问时会一起分析' : composerHint }}
        </p>
      </footer>
    </main>

    <!-- ══════════ 知识库弹窗 ══════════ -->
    <Dialog v-model="docDialogVisible" title="知识库" width="720">
      <div class="ai-agent__doc-toolbar">
        <el-upload
          :show-file-list="false"
          :before-upload="handleUpload"
          accept=".txt,.md,.pdf,.docx"
        >
          <el-button :loading="uploading" type="primary" size="small">
            {{ uploading ? '上传并向量化中…' : '上传文档' }}
          </el-button>
        </el-upload>
        <span class="ai-agent__doc-hint">支持 txt / md / pdf / docx</span>
      </div>

      <el-table v-loading="docLoading" :data="docList" size="small" class="mt-12px">
        <el-table-column label="文档名称" prop="name" min-width="240" show-overflow-tooltip />
        <el-table-column label="状态" align="center" width="100">
          <template #default="scope">
            <el-tag :type="docStatusTag(scope.row.status)" size="small">
              {{ docStatusLabel(scope.row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="分块" align="right" prop="chunkCount" width="80" />
        <el-table-column label="操作" align="center" width="70">
          <template #default="scope">
            <el-button link size="small" type="danger" @click="handleDocDelete(scope.row.id)">
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <template #footer>
        <el-button @click="docDialogVisible = false">关闭</el-button>
      </template>
    </Dialog>
  </div>
</template>

<script lang="ts" setup>
import * as AiApi from '@/api/ai'
import { ElMessageBox } from 'element-plus'

defineOptions({ name: 'AiQa' })

const message = useMessage()

// ────────────────────── 模式 ──────────────────────
type Mode = 'rag' | 'agent'
const mode = ref<Mode>('rag')

const modeHint = computed(() =>
  mode.value === 'rag' ? '纯 RAG 检索 · 快' : 'Agent 循环 · 可调工具'
)

const welcomeSub = computed(() =>
  mode.value === 'rag'
    ? '基于建筑工程规范知识库作答，每条结论都给出出处'
    : '可以查规范、查项目、查库存、查申领单，自己决定用什么工具'
)

const inputPlaceholder = computed(() =>
  mode.value === 'rag'
    ? '问一条规范，例如：混凝土浇筑后多久开始养护'
    : '试试问：项目 8001 的库存还有多少？'
)

const composerHint = computed(() =>
  attachment.value
    ? '已附加文件，提问时会一起分析'
    : mode.value === 'rag'
      ? '纯知识库检索，响应快 · 可上传文件一起分析'
      : '可查项目/库存/申领单 · 可上传文件一起分析'
)

const currentSamples = computed(() =>
  mode.value === 'rag' ? RAG_SAMPLES : AGENT_SAMPLES
)

const RAG_SAMPLES = [
  '灌注桩每浇筑多少立方米留置一组试件？',
  '标准养护室的温度和湿度要求是多少？',
  '袋装水泥多少吨为一批？',
  '隐蔽工程覆盖前必须经过谁验收？'
]

const AGENT_SAMPLES = [
  '项目 8001 的库存还有多少？',
  '帮我查一下有哪些执行中的项目',
  '灌注桩试件留置数量有什么规定？',
  '你好，你能做什么？'
]

// ────────────────────── 消息 ──────────────────────
interface Msg {
  role: 'user' | 'assistant'
  content: string
  rejected?: boolean
  rejectReason?: string
  references?: AiApi.QaReference[]
  toolCalls?: ToolCallItem[]
  latencyMs?: number
  totalTokens?: number
  iterations?: number
  traceId?: string
  /** 流式状态（W8-P16）：执行计划步骤 */
  planSteps?: string[]
  /** 流式中：是否还在生成 */
  streaming?: boolean
  /** 工具区块整体折叠（W8-P17） */
  toolsCollapsed?: boolean
}

/**
 * 工具调用项（前端展示态）
 *
 * <p>比后端的 ToolCallDetail 多一个 {@code expanded}——那是纯粹的 UI 状态，
 * 不该污染 API 类型定义。</p>
 */
interface ToolCallItem {
  toolName: string
  arguments: string
  result: string
  elapsedMs: number
  /** 单条工具详情是否展开 */
  expanded?: boolean
}

const messages = ref<Msg[]>([])
const question = ref('')
const asking = ref(false)
const scrollRef = ref<HTMLElement>()

// ────────────────────── 附件（W8-P15）──────────────────────
const attachment = ref<AiApi.AttachmentRespVO | null>(null)
const attachmentLoading = ref(false)
const fileInputRef = ref<HTMLInputElement>()

/** 触发系统文件选择器 */
const triggerFilePick = () => {
  fileInputRef.value?.click()
}

/** 文件选中后：上传解析（不入知识库，只拿文本） */
const handleFileChange = async (e: Event) => {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  // 立即清空 input.value，否则选同一个文件第二次不触发 change
  input.value = ''
  if (!file) {
    return
  }

  // 前端先做体积校验：50MB 以上的文件解析会把服务端内存打满
  if (file.size > 50 * 1024 * 1024) {
    message.error('文件超过 50MB，请拆分后再传')
    return
  }

  attachmentLoading.value = true
  try {
    const res = (await AiApi.parseAttachment(file)) as unknown as AiApi.AttachmentRespVO
    if (res?.failReason) {
      message.error(`解析失败：${res.failReason}`)
      attachment.value = null
    } else if (res?.text) {
      attachment.value = res
      message.success(`「${res.fileName}」解析完成，${res.charCount} 字`)
      if (res.truncated) {
        message.warning(`文件较长，已截断到 ${res.charCount} 字（原文 ${res.originalCharCount} 字）`)
      }
    } else {
      message.error('解析结果为空')
    }
  } catch (err: any) {
    message.error(`上传失败：${err?.message || '请重试'}`)
  } finally {
    attachmentLoading.value = false
  }
}

/**
 * 把附件文本拼进问题
 *
 * 为什么不单独传给后端：附件是「一次性的提问上下文」，
 * 拼进 question 最简单——后端不需要新增字段，且天然随会话历史一起保存。
 */
const buildQuestionWithAttachment = (q: string) => {
  if (!attachment.value?.text) {
    return q
  }
  return (
    `【用户上传的文件：${attachment.value.fileName}】\n` +
    `----- 文件内容开始 -----\n` +
    `${attachment.value.text}\n` +
    `----- 文件内容结束 -----\n\n` +
    `基于以上文件内容回答：${q}`
  )
}

// ────────────────────── 会话 ──────────────────────
const sessions = ref<AiApi.ChatSessionVO[]>([])
const sessionLoading = ref(false)
const activeSessionId = ref<number>()

/** 加载会话列表（修复「会话不显示」的核心） */
const loadSessions = async () => {
  sessionLoading.value = true
  try {
    const data = (await AiApi.getSessionList(30)) as unknown as AiApi.ChatSessionVO[]
    sessions.value = Array.isArray(data) ? data : []
  } catch {
    sessions.value = []
  } finally {
    sessionLoading.value = false
  }
}

/** 切换会话：拉取历史消息 */
const switchSession = async (s: AiApi.ChatSessionVO) => {
  if (s.id === activeSessionId.value) {
    return
  }
  activeSessionId.value = s.id
  try {
    const list = (await AiApi.getSessionMessages(s.id, 50)) as unknown as AiApi.ChatMessageVO[]
    messages.value = (Array.isArray(list) ? list : []).map((m) => ({
      role: m.role === 'user' ? 'user' : 'assistant',
      content: m.content,
      rejected: m.rejected,
      rejectReason: m.rejectReason,
      latencyMs: m.latencyMs
    }))
    scrollToBottom()
  } catch {
    messages.value = []
  }
}

/** 新对话：清空当前会话上下文 */
const startNewSession = () => {
  activeSessionId.value = undefined
  messages.value = []
  question.value = ''
}

const switchMode = (m: Mode) => {
  if (m === mode.value) {
    return
  }
  mode.value = m
  // 切模式不中断历史展示，只是后续提问走不同接口
}

// ────────────────────── 提问 ──────────────────────
const handleAsk = async () => {
  const q = question.value.trim()
  if (!q || asking.value) {
    return
  }
  await doAsk(q)
}

const askDirectly = async (q: string) => {
  if (asking.value) {
    return
  }
  await doAsk(q)
}

const doAsk = async (q: string) => {
  // 有附件时把文件内容拼进问题（用户看到的是自己的原问题，发出去的是带文件的）
  const effectiveQuestion = buildQuestionWithAttachment(q)

  messages.value.push({ role: 'user', content: q })
  question.value = ''
  asking.value = true
  scrollToBottom()

  try {
    if (mode.value === 'agent') {
      // Agent 模式：走 SSE 流式，实时展示计划/工具/文本
      await askAgentByStream(effectiveQuestion)
    } else {
      // RAG 模式：纯知识库检索（一次性返回，本身很快）
      const res = (await AiApi.askQuestion({
        question: effectiveQuestion,
        sessionId: activeSessionId.value
      })) as unknown as AiApi.QaAnswerResp

      if ((res as any).sessionId) {
        activeSessionId.value = (res as any).sessionId
      }
      messages.value.push({
        role: 'assistant',
        content: res.content || '',
        rejected: res.rejected,
        rejectReason: res.rejectReason,
        references: res.references,
        latencyMs: res.latencyMs,
        totalTokens: res.totalTokens
      })
    }

    // 附件是一次性的：发完就清空，避免下一轮又带上一份旧文件
    attachment.value = null

    // 每次提问后刷新会话列表（新会话会出现，旧会话的计数会更新）
    await loadSessions()
  } catch (e: any) {
    messages.value.push({
      role: 'assistant',
      content: '',
      rejected: true,
      rejectReason: `请求失败：${e?.message || '请重试'}`
    })
  } finally {
    asking.value = false
    scrollToBottom()
  }
}

/**
 * Agent 流式执行（W8-P16，P4）
 *
 * 先插入一条空的 assistant 消息占位，然后随事件不断更新它——
 * 这样用户能看到「计划 → 调工具 → 文字逐字出现」的完整过程。
 */
const askAgentByStream = async (q: string) => {
  // 占位消息（流式更新目标）
  const placeholder: Msg = {
    role: 'assistant',
    content: '',
    streaming: true,
    planSteps: [],
    toolCalls: [],
    toolsCollapsed: false
  }
  messages.value.push(placeholder)
  const idx = messages.value.length - 1
  const msg = messages.value[idx]

  const ctrl = new AbortController()

  await AiApi.askAgentStream(
    { question: q, sessionId: activeSessionId.value },
    {
      onPlan: (steps) => {
        msg.planSteps = steps
        scrollToBottom()
      },
      onToolStart: (toolName, args) => {
        msg.toolCalls = [...(msg.toolCalls || []), {
          toolName,
          arguments: args,
          result: '',
          elapsedMs: 0,
          expanded: false
        }]
        scrollToBottom()
      },
      onToolResult: (toolName, result, elapsedMs) => {
        // 回填最后一个同名且还没结果的调用
        const list = msg.toolCalls || []
        for (let i = list.length - 1; i >= 0; i--) {
          if (list[i].toolName === toolName && !list[i].result) {
            list[i] = { ...list[i], result, elapsedMs }
            break
          }
        }
        msg.toolCalls = [...list]
        scrollToBottom()
      },
      onConfirm: async (confirmationId, toolName, confirmMessage) => {
        // 高危操作：弹窗等用户决定
        try {
          await ElMessageBox.confirm(
            `${confirmMessage || '该操作需要确认'}\n\n工具：${toolLabel(toolName)}`,
            '需要你确认',
            { confirmButtonText: '批准执行', cancelButtonText: '拒绝', type: 'warning' }
          )
          await AiApi.submitConfirmation(confirmationId, true)
        } catch {
          await AiApi.submitConfirmation(confirmationId, false)
        }
      },
      onDelta: (text) => {
        msg.content += text
        scrollToBottom()
      },
      onDone: (result) => {
        msg.content = result.content || msg.content
        msg.streaming = false
        msg.traceId = result.traceId
        msg.iterations = result.iterations
        msg.totalTokens = result.totalTokens
        msg.latencyMs = result.latencyMs
        msg.rejected = result.degraded
        if (result.degraded) {
          msg.rejectReason = '智能体处理异常，已返回兜底结果'
        }
        if (result.sessionId) {
          activeSessionId.value = result.sessionId
        }
        scrollToBottom()
      },
      onError: (message) => {
        msg.streaming = false
        msg.rejected = true
        msg.rejectReason = message
      }
    },
    ctrl.signal
  )
}

// ────────────────────── 展示辅助 ──────────────────────
/** 把 [1][2] 渲染成角标，转义 HTML 防注入 */
const renderContent = (text: string) => {
  if (!text) {
    return ''
  }
  const escaped = text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
  return escaped
    .replace(/\[(\d+)\]/g, '<span class="ai-agent__cite">[$1]</span>')
    .replace(/\n/g, '<br />')
}

/** 工具名转中文（给用户看的，不是技术名） */
const toolLabel = (name: string) => {
  const map: Record<string, string> = {
    search_knowledge_base: '检索知识库',
    query_project: '查询项目',
    query_material_stock: '查询库存',
    query_requisition: '查询申领单',
    delete_temp_document: '删除临时文档'
  }
  return map[name] || name
}

/**
 * 判断工具返回是否失败
 *
 * <p>后端约定：工具返回以「错误：」「【调用被拒绝】」「【操作被拒绝】」开头表示失败。
 * 这里据此显示红色标记，让用户一眼看出哪次没查成。</p>
 */
const isToolError = (result: string) => {
  if (!result) {
    return false
  }
  const head = result.trimStart()
  return (
    head.startsWith('错误') ||
    head.startsWith('【调用被拒绝】') ||
    head.startsWith('【操作被拒绝】') ||
    head.startsWith('工具执行失败')
  )
}

/**
 * 参数 JSON 美化
 *
 * <p>模型传来的 arguments 是紧凑 JSON 字符串（如 {@code {"projectId":8001}}），
 * 展开成两行更易读。解析失败就原样显示——不能因为格式化把内容搞丢。</p>
 */
const prettyJson = (raw: string) => {
  if (!raw) {
    return '(无参数)'
  }
  try {
    return JSON.stringify(JSON.parse(raw), null, 2)
  } catch {
    return raw
  }
}

const scrollToBottom = () => {
  nextTick(() => {
    if (scrollRef.value) {
      scrollRef.value.scrollTop = scrollRef.value.scrollHeight
    }
  })
}

const autoGrow = (e: Event) => {
  const el = e.target as HTMLTextAreaElement
  el.style.height = 'auto'
  el.style.height = Math.min(el.scrollHeight, 120) + 'px'
}

// ────────────────────── 文档管理 ──────────────────────
const docDialogVisible = ref(false)
const docLoading = ref(false)
const uploading = ref(false)
const docList = ref<AiApi.AiDocVO[]>([])
const docTotal = ref(0)

const docStatusLabel = (s: number) => ['待向量化', '已向量化', '向量化失败'][s] ?? '未知'
const docStatusTag = (s: number) => (['info', 'success', 'danger'] as const)[s] ?? 'info'

const loadDocs = async () => {
  docLoading.value = true
  try {
    const data = await AiApi.getDocPage({ pageNo: 1, pageSize: 50 })
    docList.value = data.list || []
    docTotal.value = data.total || 0
  } catch {
    docList.value = []
    docTotal.value = 0
  } finally {
    docLoading.value = false
  }
}

const handleUpload = async (file: File) => {
  uploading.value = true
  try {
    const res: any = await AiApi.uploadDoc(file)
    if (res?.status === 1) {
      message.success(`「${res.name}」已入库，${res.chunkCount} 个分块`)
    } else {
      message.warning(`「${res?.name}」入库但向量化失败`)
    }
    await loadDocs()
  } catch (e: any) {
    message.error(`上传失败：${e?.message || '请重试'}`)
  } finally {
    uploading.value = false
  }
  return false
}

const handleDocDelete = async (id: number) => {
  try {
    await message.delConfirm()
    await AiApi.deleteDoc(id)
    message.success('已删除')
    await loadDocs()
  } catch {}
}

// ────────────────────── 初始化 ──────────────────────
onMounted(async () => {
  await Promise.all([loadSessions(), loadDocs()])
})
</script>

<style lang="scss" scoped>
/*
 * 超级智能体页面
 *
 * 视觉参照豆包（Doubao）：窄左栏 + 宽中区 + 居中大标题空状态 + 胶囊模式切换。
 * 但只保留我们有实现的入口——豆包的新任务/工作台/定时任务/插件等一律不加。
 *
 * 配色：冷灰底 + 单蓝强调（与系统其余页面一致，不另起炉灶）
 */
.ai-agent {
  --ink: #141c24;
  --quarry: #5a6b7a;
  --muted: #9aa5b1;
  --rule: #e8ecf0;
  --paper: #fbfcfd;
  --accent: #1f6fb2;
  --accent-soft: #eef4fa;

  display: flex;
  height: calc(100vh - 120px);
  min-height: 560px;
  overflow: hidden;
  background: var(--paper);
  border: 1px solid var(--rule);
  border-radius: 6px;
}

/* ═════════ 左栏 ═════════ */
.ai-agent__sidebar {
  display: flex;
  flex: 0 0 232px;
  flex-direction: column;
  background: #fff;
  border-right: 1px solid var(--rule);
}

.ai-agent__brand {
  display: flex;
  gap: 8px;
  align-items: center;
  padding: 16px 16px 12px;
}

.ai-agent__brand-mark {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  font-size: 13px;
  font-weight: 600;
  color: #fff;
  background: var(--accent);
  border-radius: 6px;
}

.ai-agent__brand-text {
  font-size: 14px;
  font-weight: 600;
  color: var(--ink);
}

.ai-agent__new {
  display: flex;
  gap: 7px;
  align-items: center;
  margin: 0 12px 8px;
  padding: 9px 12px;
  font-size: 13px;
  color: var(--ink);
  cursor: pointer;
  background: #f5f7f9;
  border: none;
  border-radius: 8px;
  transition: background 0.15s;

  &:hover {
    background: #eef2f6;
  }
}

.ai-agent__section {
  flex: 1;
  min-height: 0;
  padding: 8px 12px;
  overflow-y: auto;
}

.ai-agent__section-label {
  margin: 4px 0 8px;
  font-size: 11px;
  color: var(--muted);
}

.ai-agent__hint {
  padding: 16px 4px;
  font-size: 12px;
  color: var(--muted);
  text-align: center;
}

.ai-agent__session-list {
  padding: 0;
  margin: 0;
  list-style: none;
}

.ai-agent__session {
  display: flex;
  gap: 7px;
  align-items: center;
  padding: 8px 10px;
  margin-bottom: 2px;
  cursor: pointer;
  border-radius: 7px;

  &:hover {
    background: #f5f7f9;
  }

  &.is-active {
    background: var(--accent-soft);
  }
}

.ai-agent__session-icon {
  flex: none;
  color: var(--muted);
}

.ai-agent__session-title {
  flex: 1;
  overflow: hidden;
  font-size: 12.5px;
  color: var(--ink);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ai-agent__session-count {
  flex: none;
  font-size: 10.5px;
  color: var(--muted);
}

.ai-agent__footer {
  padding: 10px 12px 14px;
  border-top: 1px solid var(--rule);
}

.ai-agent__footer-btn {
  display: flex;
  gap: 7px;
  align-items: center;
  width: 100%;
  padding: 8px 10px;
  font-size: 12.5px;
  color: var(--quarry);
  cursor: pointer;
  background: transparent;
  border: none;
  border-radius: 7px;

  &:hover {
    color: var(--accent);
    background: var(--accent-soft);
  }
}

.ai-agent__badge {
  padding: 1px 6px;
  margin-left: auto;
  font-size: 10.5px;
  color: var(--muted);
  background: #f0f3f6;
  border-radius: 8px;
}

/* ═════════ 中区 ═════════ */
.ai-agent__main {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
}

.ai-agent__header {
  display: flex;
  gap: 14px;
  align-items: center;
  justify-content: center;
  padding: 14px 20px;
  border-bottom: 1px solid var(--rule);
}

/* 胶囊模式切换（学豆包） */
.ai-agent__mode-switch {
  display: inline-flex;
  padding: 3px;
  background: #f2f5f8;
  border-radius: 10px;
}

.ai-agent__mode {
  padding: 7px 20px;
  font-size: 13px;
  color: var(--quarry);
  cursor: pointer;
  background: transparent;
  border: none;
  border-radius: 8px;
  transition: all 0.18s;

  &.is-active {
    color: var(--ink);
    background: #fff;
    box-shadow: 0 1px 3px rgb(20 28 36 / 8%);
  }
}

.ai-agent__mode-hint {
  font-size: 11.5px;
  color: var(--muted);
}

.ai-agent__messages {
  flex: 1;
  padding: 24px 32px;
  overflow-y: auto;
}

/* 空状态（学豆包：居中大标题） */
.ai-agent__welcome {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  text-align: center;
}

.ai-agent__welcome-title {
  margin: 0 0 10px;
  font-size: 26px;
  font-weight: 600;
  color: var(--ink);
  letter-spacing: -0.01em;
}

.ai-agent__welcome-sub {
  margin: 0 0 32px;
  font-size: 13px;
  color: var(--quarry);
}

.ai-agent__samples {
  display: flex;
  flex-direction: column;
  gap: 9px;
  width: 100%;
  max-width: 480px;
}

.ai-agent__sample {
  padding: 11px 16px;
  font-size: 13px;
  color: var(--ink);
  text-align: left;
  cursor: pointer;
  background: #fff;
  border: 1px solid var(--rule);
  border-radius: 10px;
  transition: all 0.15s;

  &:hover {
    color: var(--accent);
    border-color: var(--accent);
    box-shadow: 0 2px 8px rgb(31 111 178 / 8%);
  }
}

/* 消息 */
.ai-agent__msg {
  margin-bottom: 22px;
}

.ai-agent__bubble {
  max-width: 76%;
  padding: 10px 14px;
  margin-left: auto;
  font-size: 13.5px;
  line-height: 1.65;
  color: var(--ink);
  background: var(--accent-soft);
  border-radius: 10px 10px 3px 10px;
}

.ai-agent__content {
  font-size: 14px;
  line-height: 1.8;
  color: var(--ink);
}

.ai-agent__content :deep(.ai-agent__cite) {
  padding: 0 2px;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11px;
  color: var(--accent);
  vertical-align: super;
}

/* 引用 */
.ai-agent__refs {
  margin-top: 14px;
}

.ai-agent__refs-label {
  margin: 0 0 7px;
  font-size: 11px;
  color: var(--muted);
}

.ai-agent__ref {
  display: flex;
  gap: 8px;
  align-items: flex-start;
  padding: 9px 11px;
  margin-bottom: 6px;
  background: #fff;
  border: 1px solid var(--rule);
  border-radius: 8px;
}

.ai-agent__ref-idx {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 17px;
  height: 17px;
  margin-top: 1px;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 10.5px;
  color: #fff;
  background: var(--accent);
  border-radius: 4px;
}

.ai-agent__ref-text {
  flex: 1;
  overflow: hidden;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11.5px;
  line-height: 1.65;
  color: var(--quarry);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}

.ai-agent__ref-score {
  flex: none;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 10.5px;
  color: var(--muted);
}

/* 执行计划（W8-P16） */
.ai-agent__plan {
  margin-top: 12px;
  padding: 10px 14px;
  background: #f8fafc;
  border: 1px solid var(--rule);
  border-radius: 8px;
}

.ai-agent__plan-label {
  display: flex;
  gap: 5px;
  align-items: center;
  margin: 0 0 8px;
  font-size: 11.5px;
  color: var(--quarry);
}

.ai-agent__plan-list {
  padding-left: 20px;
  margin: 0;
  font-size: 12.5px;
  line-height: 1.8;
  color: var(--ink);

  li::marker {
    color: var(--muted);
    font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  }
}

/* 流式光标：生成中显示闪烁竖线 */
.ai-agent__cursor {
  display: inline-block;
  width: 2px;
  height: 14px;
  margin-left: 2px;
  vertical-align: text-bottom;
  background: var(--accent);
  animation: ai-agent-blink 1s step-end infinite;
}

@keyframes ai-agent-blink {
  0%,
  100% {
    opacity: 1;
  }

  50% {
    opacity: 0;
  }
}

/* 工具调用链（学豆包的「思考过程」） */
.ai-agent__tools {
  margin-top: 12px;
  padding: 10px 12px;
  background: #f7f9fb;
  border-left: 2px solid var(--accent);
  border-radius: 0 8px 8px 0;
}

.ai-agent__tools-label {
  display: flex;
  gap: 5px;
  align-items: center;
  margin: 0 0 7px;
  font-size: 11px;
  color: var(--quarry);
  cursor: pointer;
  user-select: none;

  &:hover {
    color: var(--accent);
  }
}

/* 工具项（W8-P17：可展开查看参数与返回内容） */
.ai-agent__tool {
  margin-bottom: 4px;
  border-radius: 6px;
  transition: background 0.12s;

  &.is-open {
    background: #fff;
    box-shadow: inset 0 0 0 1px var(--rule);
  }
}

.ai-agent__tool-head {
  display: flex;
  gap: 6px;
  align-items: center;
  padding: 5px 6px;
  font-size: 12px;
  cursor: pointer;
  border-radius: 6px;

  &:hover {
    background: #eef2f6;
  }
}

.ai-agent__tool-caret {
  flex: none;
  color: var(--muted);
}

.ai-agent__tool-name {
  flex: 1;
  color: var(--ink);
}

.ai-agent__tool-status {
  flex: none;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 10.5px;
  color: var(--muted);
}

.ai-agent__tool-ok {
  color: #2f9e5f;
}

.ai-agent__tool-fail {
  color: #d9534f;
}

.ai-agent__tool-running {
  color: var(--accent);
}

.ai-agent__tool-running-inline {
  font-weight: 400;
  color: var(--accent);
}

/* 展开区 */
.ai-agent__tool-body {
  padding: 2px 8px 8px;
}

.ai-agent__tool-sub {
  margin: 8px 0 4px;
  font-size: 10.5px;
  color: var(--muted);
}

.ai-agent__tool-code {
  max-height: 220px;
  padding: 8px 10px;
  margin: 0;
  overflow: auto;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11px;
  line-height: 1.6;
  color: var(--ink);
  white-space: pre-wrap;
  word-break: break-word;
  background: #f7f9fb;
  border-radius: 4px;
}

.ai-agent__reject {
  display: flex;
  gap: 8px;
  align-items: center;
  padding: 11px 13px;
  font-size: 12.5px;
  color: var(--quarry);
  background: #fdf8ed;
  border: 1px solid #f0e0bd;
  border-radius: 8px;
}

.ai-agent__meta {
  display: flex;
  gap: 4px;
  margin-top: 7px;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 10.5px;
  color: var(--muted);
}

.ai-agent__trace {
  cursor: help;
}

/* 加载 */
.ai-agent__loading {
  display: flex;
  gap: 6px;
  align-items: center;
  font-size: 12px;
  color: var(--quarry);
}

.ai-agent__dot {
  width: 4px;
  height: 4px;
  background: var(--accent);
  border-radius: 50%;
  animation: ai-agent-bounce 1.2s infinite ease-in-out;

  &:nth-child(2) {
    animation-delay: 0.15s;
  }

  &:nth-child(3) {
    animation-delay: 0.3s;
  }
}

@keyframes ai-agent-bounce {
  0%,
  80%,
  100% {
    opacity: 0.3;
    transform: translateY(0);
  }

  40% {
    opacity: 1;
    transform: translateY(-3px);
  }
}

@media (prefers-reduced-motion: reduce) {
  .ai-agent__dot {
    animation: none;
  }
}

/* ═════════ 附件预览（已选未发）═════════ */
.ai-agent__attach-preview {
  display: flex;
  gap: 7px;
  align-items: center;
  padding: 7px 11px;
  margin-bottom: 8px;
  font-size: 12px;
  color: var(--quarry);
  background: #f2f6fa;
  border: 1px solid #dbe6f0;
  border-radius: 9px;
}

.ai-agent__attach-name {
  font-weight: 500;
  color: var(--ink);
}

.ai-agent__attach-size {
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 10.5px;
  color: var(--muted);
}

.ai-agent__attach-remove {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  margin-left: auto;
  color: var(--muted);
  cursor: pointer;
  background: transparent;
  border: none;
  border-radius: 4px;

  &:hover {
    color: var(--ink);
    background: #e2eaf2;
  }
}

/* 左下角上传按钮 */
.ai-agent__attach-btn {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  color: var(--quarry);
  cursor: pointer;
  background: transparent;
  border: none;
  border-radius: 7px;
  transition: all 0.15s;

  &:hover:not(:disabled) {
    color: var(--accent);
    background: var(--accent-soft);
  }

  &:disabled {
    cursor: not-allowed;
    opacity: 0.4;
  }
}

/* ═════════ 输入区（学豆包的宽输入框）═════════ */
.ai-agent__composer {
  padding: 12px 32px 18px;
}

.ai-agent__input-wrap {
  display: flex;
  gap: 8px;
  align-items: flex-end;
  padding: 10px 12px;
  background: #fff;
  border: 1px solid var(--rule);
  border-radius: 14px;
  transition: border-color 0.15s, box-shadow 0.15s;

  &:focus-within {
    border-color: var(--accent);
    box-shadow: 0 0 0 3px rgb(31 111 178 / 8%);
  }
}

.ai-agent__input {
  flex: 1;
  max-height: 120px;
  padding: 2px 0;
  font-family: inherit;
  font-size: 13.5px;
  line-height: 1.6;
  color: var(--ink);
  resize: none;
  background: transparent;
  border: none;
  outline: none;
}

.ai-agent__send {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  color: #fff;
  cursor: pointer;
  background: var(--accent);
  border: none;
  border-radius: 8px;

  &:disabled {
    cursor: not-allowed;
    opacity: 0.35;
  }
}

.ai-agent__composer-hint {
  margin: 7px 0 0;
  font-size: 11px;
  color: var(--muted);
  text-align: center;
}

/* 文档弹窗 */
.ai-agent__doc-toolbar {
  display: flex;
  gap: 12px;
  align-items: center;
}

.ai-agent__doc-hint {
  font-size: 12px;
  color: var(--quarry);
}

/* ═════════ 响应式 ═════════ */
@media (max-width: 960px) {
  .ai-agent__sidebar {
    flex-basis: 180px;
  }

  .ai-agent__messages,
  .ai-agent__composer {
    padding-right: 18px;
    padding-left: 18px;
  }

  .ai-agent__welcome-title {
    font-size: 21px;
  }
}
</style>
