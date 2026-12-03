<template>
  <div class="ai-qa">
    <!-- 左侧：会话列表 -->
    <aside class="ai-qa__sessions">
      <button class="ai-qa__new" @click="startNewSession">
        <Icon icon="ep:plus" :size="14" />
        <span>新对话</span>
      </button>

      <div v-if="sessions.length === 0" class="ai-qa__session-empty">还没有对话</div>

      <ul v-else class="ai-qa__session-list">
        <li
          v-for="s in sessions"
          :key="s.id"
          :class="['ai-qa__session', { 'is-active': s.id === activeSessionId }]"
          @click="activeSessionId = s.id"
        >
          <span class="ai-qa__session-title">{{ s.title }}</span>
          <span class="ai-qa__session-time">{{ s.time }}</span>
        </li>
      </ul>
    </aside>

    <!-- 中间：对话区 -->
    <main class="ai-qa__main">
      <header class="ai-qa__header">
        <div>
          <h1 class="ai-qa__title">知识库问答</h1>
          <p class="ai-qa__subtitle">
            基于工程规范作答，每条结论都给出出处
          </p>
        </div>
        <button class="ai-qa__docs-btn" @click="docDialogVisible = true">
          <Icon icon="ep:files" :size="14" />
          <span>知识库 {{ docTotal }} 份</span>
        </button>
      </header>

      <!-- 对话消息 -->
      <div ref="scrollRef" class="ai-qa__messages">
        <!-- 空状态：给示例问题，不是「暂无数据」 -->
        <div v-if="currentMessages.length === 0" class="ai-qa__empty">
          <p class="ai-qa__empty-lead">问一条规范，不必翻 PDF</p>
          <div class="ai-qa__samples">
            <button
              v-for="q in sampleQuestions"
              :key="q"
              class="ai-qa__sample"
              @click="askDirectly(q)"
            >
              {{ q }}
            </button>
          </div>
        </div>

        <!-- 消息列表 -->
        <div
          v-for="(msg, idx) in currentMessages"
          :key="idx"
          :class="['ai-qa__msg', `ai-qa__msg--${msg.role}`]"
        >
          <!-- 用户问题 -->
          <div v-if="msg.role === 'user'" class="ai-qa__bubble ai-qa__bubble--user">
            {{ msg.content }}
          </div>

          <!-- AI 回答 -->
          <div v-else class="ai-qa__answer">
            <!-- 拒答 -->
            <div v-if="msg.rejected" class="ai-qa__reject">
              <Icon icon="ep:info-filled" :size="16" class="ai-qa__reject-icon" />
              <div>
                <p class="ai-qa__reject-title">知识库里没找到这条规定</p>
                <p class="ai-qa__reject-desc">{{ msg.rejectReason || '请换个说法，或先上传相关规范' }}</p>
              </div>
            </div>

            <!-- 正常回答 -->
            <template v-else>
              <div class="ai-qa__content" v-html="renderAnswer(msg.content)" />

              <!-- 签名元素：引用卡 -->
              <div v-if="msg.references && msg.references.length" class="ai-qa__refs">
                <p class="ai-qa__refs-label">出处</p>
                <div
                  v-for="ref in msg.references"
                  :key="ref.chunkId"
                  class="ai-qa__ref"
                  @click="highlightChunk(ref)"
                >
                  <div class="ai-qa__ref-head">
                    <span class="ai-qa__ref-index">{{ ref.index }}</span>
                    <span class="ai-qa__ref-name">{{ docNameOf(ref.docId) }}</span>
                  </div>
                  <p class="ai-qa__ref-snippet">{{ ref.snippet }}</p>
                  <div class="ai-qa__ref-foot">
                    <span>第 {{ ref.chunkIndex + 1 }} 块</span>
                    <span class="ai-qa__ref-score">相关度 {{ (ref.score ?? 0).toFixed(3) }}</span>
                  </div>
                </div>
              </div>
            </template>

            <div class="ai-qa__meta">
              {{ msg.latencyMs }}ms · {{ msg.totalTokens }} tokens
            </div>
          </div>
        </div>

        <!-- 加载中 -->
        <div v-if="asking" class="ai-qa__loading">
          <span class="ai-qa__dot" />
          <span class="ai-qa__dot" />
          <span class="ai-qa__dot" />
          <span class="ai-qa__loading-text">正在检索知识库…</span>
        </div>
      </div>

      <!-- 提问框 -->
      <footer class="ai-qa__composer">
        <textarea
          v-model="question"
          class="ai-qa__input"
          :disabled="asking"
          placeholder="问一条规范，例如：混凝土浇筑后多久开始养护"
          rows="2"
          @keydown.enter.exact.prevent="handleAsk"
        />
        <button
          class="ai-qa__send"
          :disabled="asking || !question.trim()"
          @click="handleAsk"
        >
          {{ asking ? '检索中…' : '提问' }}
        </button>
      </footer>
    </main>

    <!-- 右侧：检索详情（RAG 不应该是黑盒） -->
    <aside class="ai-qa__retrieval">
      <p class="ai-qa__panel-title">检索详情</p>

      <template v-if="lastRetrieval">
        <div class="ai-qa__stat-row">
          <span class="ai-qa__stat">
            <em>{{ lastRetrieval.candidateCount }}</em>
            <small>召回</small>
          </span>
          <span class="ai-qa__stat">
            <em>{{ lastRetrieval.usedCount }}</em>
            <small>送入 LLM</small>
          </span>
          <span class="ai-qa__stat">
            <em>{{ (lastRetrieval.topScore ?? 0).toFixed(2) }}</em>
            <small>最高分</small>
          </span>
        </div>

        <p class="ai-qa__panel-note">
          检索耗时 {{ lastRetrieval.retrievalMs }}ms
          <template v-if="lastRetrieval.belowThreshold"> · 低于阈值，触发拒答</template>
        </p>

        <div class="ai-qa__chunk-list">
          <div
            v-for="ref in lastReferences"
            :key="ref.chunkId"
            :class="['ai-qa__chunk', { 'is-active': activeChunkId === ref.chunkId }]"
            @click="activeChunkId = ref.chunkId"
          >
            <div class="ai-qa__chunk-head">
              <span class="ai-qa__chunk-id">#{{ ref.chunkIndex + 1 }}</span>
              <span class="ai-qa__chunk-score">{{ (ref.score ?? 0).toFixed(3) }}</span>
            </div>
            <p class="ai-qa__chunk-text">{{ ref.snippet }}</p>
          </div>
        </div>
      </template>

      <p v-else class="ai-qa__panel-empty">
        提一个问题后，这里会显示召回了哪些段落、相关度多少
      </p>
    </aside>

    <!-- 知识库管理弹窗 -->
    <Dialog v-model="docDialogVisible" title="知识库" width="720">
      <div class="ai-qa__doc-toolbar">
        <el-upload
          :show-file-list="false"
          :before-upload="handleUpload"
          accept=".txt,.md,.pdf,.docx"
        >
          <el-button :loading="uploading" type="primary" size="small">
            {{ uploading ? '上传并向量化中…' : '上传文档' }}
          </el-button>
        </el-upload>
        <span class="ai-qa__doc-hint">支持 txt / md / pdf / docx</span>
      </div>

      <el-table v-loading="docLoading" :data="docList" size="small" class="mt-12px">
        <el-table-column label="文档名称" prop="name" min-width="220" show-overflow-tooltip />
        <el-table-column label="状态" align="center" width="110">
          <template #default="scope">
            <el-tag :type="docStatusTag(scope.row.status)" size="small">
              {{ docStatusLabel(scope.row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="分块数" align="right" prop="chunkCount" width="90" />
        <el-table-column label="操作" align="center" width="80">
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

defineOptions({ name: 'AiQa' })

const message = useMessage()

// ---------------- 状态 ----------------
const question = ref('')
const asking = ref(false)
const scrollRef = ref<HTMLElement>()

interface Msg {
  role: 'user' | 'assistant'
  content: string
  rejected?: boolean
  rejectReason?: string
  references?: AiApi.QaReference[]
  retrieval?: AiApi.QaRetrievalSummary
  latencyMs?: number
  totalTokens?: number
}

interface Session {
  id: number
  title: string
  time: string
  messages: Msg[]
}

const sessions = ref<Session[]>([])
const activeSessionId = ref<number>(0)
let sessionSeq = 1

const activeChunkId = ref<number>()

// 示例问题：直接取自知识库真实内容，确保点了能答上来
const sampleQuestions = [
  '混凝土浇筑后多久开始养护？养护时间要求是多少？',
  '钢筋复检多少吨为一批？',
  '水泥袋装和散装分别多少吨抽检一次？',
  '隐蔽工程覆盖前必须经过谁验收？'
]

const currentSession = computed(() =>
  sessions.value.find((s) => s.id === activeSessionId.value)
)
const currentMessages = computed(() => currentSession.value?.messages ?? [])

/** 最近一次回答的检索详情（右侧面板用） */
const lastAssistantMsg = computed(() => {
  const msgs = currentMessages.value
  for (let i = msgs.length - 1; i >= 0; i--) {
    if (msgs[i].role === 'assistant') {
      return msgs[i]
    }
  }
  return null
})
const lastRetrieval = computed(() => lastAssistantMsg.value?.retrieval)
const lastReferences = computed(() => lastAssistantMsg.value?.references ?? [])

// ---------------- 会话管理 ----------------
const startNewSession = () => {
  const id = sessionSeq++
  sessions.value.unshift({
    id,
    title: '新对话',
    time: new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' }),
    messages: []
  })
  activeSessionId.value = id
}

const ensureSession = (): Session => {
  let s = currentSession.value
  if (!s) {
    startNewSession()
    s = currentSession.value!
  }
  return s
}

// ---------------- 提问 ----------------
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
  const session = ensureSession()
  session.messages.push({ role: 'user', content: q })

  // 首条问题作为会话标题（截断到 14 字）
  if (session.title === '新对话') {
    session.title = q.length > 14 ? q.slice(0, 14) + '…' : q
  }

  question.value = ''
  asking.value = true
  scrollToBottom()

  try {
    const res = (await AiApi.askQuestion({ question: q })) as unknown as AiApi.QaAnswerResp
    session.messages.push({
      role: 'assistant',
      content: res.content || '',
      rejected: res.rejected,
      rejectReason: res.rejectReason,
      references: res.references || [],
      retrieval: res.retrieval,
      latencyMs: res.latencyMs,
      totalTokens: res.totalTokens
    })
  } catch (e: any) {
    session.messages.push({
      role: 'assistant',
      content: '',
      rejected: true,
      rejectReason: `检索失败：${e?.message || '请重试'}`
    })
  } finally {
    asking.value = false
    scrollToBottom()
  }
}

const scrollToBottom = () => {
  nextTick(() => {
    if (scrollRef.value) {
      scrollRef.value.scrollTop = scrollRef.value.scrollHeight
    }
  })
}

/** 把回答里的 [1][2] 渲染成可点击的引用角标 */
const renderAnswer = (text: string) => {
  if (!text) {
    return ''
  }
  // 先转义 HTML，避免模型输出注入；再处理引用编号与换行
  const escaped = text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
  return escaped
    .replace(/\[(\d+)\]/g, '<span class="ai-qa__cite">[$1]</span>')
    .replace(/\n/g, '<br />')
}

const highlightChunk = (ref: AiApi.QaReference) => {
  activeChunkId.value = ref.chunkId
}

// ---------------- 文档管理 ----------------
const docDialogVisible = ref(false)
const docLoading = ref(false)
const uploading = ref(false)
const docList = ref<AiApi.AiDocVO[]>([])
const docTotal = ref(0)

const docStatusLabel = (s: number) => ['待向量化', '已向量化', '向量化失败'][s] ?? '未知'
const docStatusTag = (s: number) => (['info', 'success', 'danger'] as const)[s] ?? 'info'

const docNameMap = computed(() => {
  const m: Record<number, string> = {}
  docList.value.forEach((d) => (m[d.id] = d.name))
  return m
})
const docNameOf = (docId: number) => docNameMap.value[docId] || `文档 #${docId}`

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
      message.warning(`「${res?.name}」入库但向量化失败：${res?.failReason || '格式不支持'}`)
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

// ---------------- 初始化 ----------------
onMounted(async () => {
  startNewSession()
  await loadDocs()
})
</script>

<style lang="scss" scoped>
/*
 * AI 问答页样式
 *
 * 设计要点（见 docs/design/design-notes-ai-qa.md）：
 *   · 全局只有一个强调色 accent（#1F6FB2），其余靠灰度层次
 *   · 回答正文用无衬线，引用原文用等宽 —— 视觉上区分「模型说的」与「规范原文」
 *   · 三栏布局：会话 / 对话 / 检索详情，右侧常驻让 RAG 过程可见
 */
.ai-qa {
  --ink: #141c24;
  --quarry: #5a6b7a;
  --rule: #dde3e9;
  --paper: #fbfcfd;
  --accent: #1f6fb2;

  display: flex;
  height: calc(100vh - 120px);
  min-height: 520px;
  overflow: hidden;
  background: var(--paper);
  border: 1px solid var(--rule);
  border-radius: 4px;
}

/* ---------- 左侧：会话 ---------- */
.ai-qa__sessions {
  display: flex;
  flex: 0 0 220px;
  flex-direction: column;
  padding: 16px 12px;
  background: #fff;
  border-right: 1px solid var(--rule);
}

.ai-qa__new {
  display: flex;
  gap: 6px;
  align-items: center;
  justify-content: center;
  width: 100%;
  padding: 8px;
  font-size: 13px;
  color: var(--accent);
  cursor: pointer;
  background: #fff;
  border: 1px solid var(--rule);
  border-radius: 4px;
  transition: border-color 0.15s;

  &:hover {
    border-color: var(--accent);
  }
}

.ai-qa__session-empty {
  padding: 24px 8px;
  font-size: 12px;
  color: var(--quarry);
  text-align: center;
}

.ai-qa__session-list {
  padding: 0;
  margin: 12px 0 0;
  overflow-y: auto;
  list-style: none;
}

.ai-qa__session {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px 10px;
  margin-bottom: 2px;
  cursor: pointer;
  border-radius: 4px;

  &:hover {
    background: #f5f7f9;
  }

  &.is-active {
    background: #eef4fa;
  }
}

.ai-qa__session-title {
  overflow: hidden;
  font-size: 13px;
  color: var(--ink);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ai-qa__session-time {
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11px;
  color: var(--quarry);
}

/* ---------- 中间：对话 ---------- */
.ai-qa__main {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
}

.ai-qa__header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  padding: 16px 20px;
  border-bottom: 1px solid var(--rule);
}

.ai-qa__title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: var(--ink);
}

.ai-qa__subtitle {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--quarry);
}

.ai-qa__docs-btn {
  display: flex;
  gap: 6px;
  align-items: center;
  padding: 6px 10px;
  font-size: 12px;
  color: var(--quarry);
  cursor: pointer;
  background: #fff;
  border: 1px solid var(--rule);
  border-radius: 4px;

  &:hover {
    color: var(--accent);
    border-color: var(--accent);
  }
}

.ai-qa__messages {
  flex: 1;
  padding: 20px;
  overflow-y: auto;
}

/* 空状态 */
.ai-qa__empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  text-align: center;
}

.ai-qa__empty-lead {
  margin: 0 0 20px;
  font-size: 15px;
  color: var(--quarry);
}

.ai-qa__samples {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
  max-width: 420px;
}

.ai-qa__sample {
  padding: 10px 14px;
  font-size: 13px;
  color: var(--ink);
  text-align: left;
  cursor: pointer;
  background: #fff;
  border: 1px solid var(--rule);
  border-radius: 4px;
  transition: all 0.15s;

  &:hover {
    color: var(--accent);
    border-color: var(--accent);
  }
}

/* 消息 */
.ai-qa__msg {
  margin-bottom: 18px;
}

.ai-qa__bubble--user {
  max-width: 78%;
  padding: 10px 14px;
  margin-left: auto;
  font-size: 13px;
  line-height: 1.6;
  color: var(--ink);
  background: #eef4fa;
  border-radius: 4px;
}

.ai-qa__answer {
  max-width: 100%;
}

.ai-qa__content {
  font-size: 13.5px;
  line-height: 1.75;
  color: var(--ink);
}

/* 引用角标：唯一的强调色落点 */
.ai-qa__content :deep(.ai-qa__cite) {
  padding: 0 3px;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11px;
  color: var(--accent);
  vertical-align: super;
}

/* 拒答：给方向而不是甩脸色 */
.ai-qa__reject {
  display: flex;
  gap: 10px;
  padding: 12px 14px;
  background: #fdf8ed;
  border: 1px solid #f0e0bd;
  border-radius: 4px;
}

.ai-qa__reject-icon {
  flex: none;
  color: #b8860b;
}

.ai-qa__reject-title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--ink);
}

.ai-qa__reject-desc {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--quarry);
}

/* 签名元素：引用卡 */
.ai-qa__refs {
  margin-top: 14px;
}

.ai-qa__refs-label {
  margin: 0 0 8px;
  font-size: 11px;
  color: var(--quarry);
  text-transform: uppercase;
  letter-spacing: 0.06em;
}

.ai-qa__ref {
  padding: 10px 12px;
  margin-bottom: 8px;
  cursor: pointer;
  background: #fff;
  border: 1px solid var(--rule);
  border-radius: 4px;
  transition: border-color 0.15s;

  &:hover {
    border-color: var(--accent);
  }
}

.ai-qa__ref-head {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 6px;
}

.ai-qa__ref-index {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11px;
  color: #fff;
  background: var(--accent);
  border-radius: 2px;
}

.ai-qa__ref-name {
  overflow: hidden;
  font-size: 12px;
  color: var(--quarry);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ai-qa__ref-snippet {
  padding: 8px 10px;
  margin: 0;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11.5px;
  line-height: 1.7;
  color: var(--ink);
  background: #f7f9fb;
  border-radius: 3px;
}

.ai-qa__ref-foot {
  display: flex;
  justify-content: space-between;
  margin-top: 6px;
  font-size: 11px;
  color: var(--quarry);
}

.ai-qa__ref-score {
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
}

.ai-qa__meta {
  margin-top: 6px;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11px;
  color: #9aa5b1;
}

/* 加载 */
.ai-qa__loading {
  display: flex;
  gap: 6px;
  align-items: center;
  font-size: 12px;
  color: var(--quarry);
}

.ai-qa__dot {
  width: 4px;
  height: 4px;
  background: var(--accent);
  border-radius: 50%;
  animation: ai-qa-bounce 1.2s infinite ease-in-out;

  &:nth-child(2) {
    animation-delay: 0.15s;
  }

  &:nth-child(3) {
    animation-delay: 0.3s;
  }
}

@keyframes ai-qa-bounce {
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
  .ai-qa__dot {
    animation: none;
  }
}

.ai-qa__loading-text {
  margin-left: 4px;
}

/* 提问框 */
.ai-qa__composer {
  display: flex;
  gap: 10px;
  align-items: flex-end;
  padding: 14px 20px;
  background: #fff;
  border-top: 1px solid var(--rule);
}

.ai-qa__input {
  flex: 1;
  padding: 9px 12px;
  font-family: inherit;
  font-size: 13px;
  line-height: 1.5;
  color: var(--ink);
  resize: none;
  border: 1px solid var(--rule);
  border-radius: 4px;
  outline: none;

  &:focus {
    border-color: var(--accent);
  }
}

.ai-qa__send {
  flex: none;
  padding: 9px 18px;
  font-size: 13px;
  color: #fff;
  cursor: pointer;
  background: var(--accent);
  border: none;
  border-radius: 4px;

  &:disabled {
    cursor: not-allowed;
    opacity: 0.45;
  }
}

/* ---------- 右侧：检索详情 ---------- */
.ai-qa__retrieval {
  flex: 0 0 300px;
  padding: 16px;
  overflow-y: auto;
  background: #fff;
  border-left: 1px solid var(--rule);
}

.ai-qa__panel-title {
  margin: 0 0 14px;
  font-size: 11px;
  color: var(--quarry);
  text-transform: uppercase;
  letter-spacing: 0.06em;
}

.ai-qa__stat-row {
  display: flex;
  gap: 8px;
}

.ai-qa__stat {
  display: flex;
  flex: 1;
  flex-direction: column;
  align-items: center;
  padding: 8px 4px;
  background: #f7f9fb;
  border-radius: 4px;

  em {
    font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
    font-size: 16px;
    font-style: normal;
    font-weight: 600;
    color: var(--ink);
  }

  small {
    margin-top: 2px;
    font-size: 10px;
    color: var(--quarry);
  }
}

.ai-qa__panel-note {
  margin: 10px 0 14px;
  font-size: 11px;
  color: var(--quarry);
}

.ai-qa__chunk {
  padding: 8px 10px;
  margin-bottom: 6px;
  cursor: pointer;
  border: 1px solid var(--rule);
  border-radius: 4px;

  &.is-active {
    border-color: var(--accent);
  }
}

.ai-qa__chunk-head {
  display: flex;
  justify-content: space-between;
  margin-bottom: 4px;
  font-family: 'SF Mono', 'Cascadia Mono', Consolas, monospace;
  font-size: 11px;
}

.ai-qa__chunk-id {
  color: var(--quarry);
}

.ai-qa__chunk-score {
  color: var(--accent);
}

.ai-qa__chunk-text {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--quarry);

  /* 检索片段最多三行，保持面板可扫读 */
  display: -webkit-box;
  overflow: hidden;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
}

.ai-qa__panel-empty {
  font-size: 12px;
  line-height: 1.7;
  color: #9aa5b1;
}

/* 文档弹窗 */
.ai-qa__doc-toolbar {
  display: flex;
  gap: 12px;
  align-items: center;
}

.ai-qa__doc-hint {
  font-size: 12px;
  color: var(--quarry);
}

/* ---------- 响应式：窄屏收起右侧面板 ---------- */
@media (max-width: 1280px) {
  .ai-qa__retrieval {
    display: none;
  }
}

@media (max-width: 900px) {
  .ai-qa__sessions {
    display: none;
  }
}
</style>
