<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { ArrowLeft, Captions, Clock3, Film, ListVideo, MessageCircle, Send } from '@lucide/vue'
import { ApiError, errorMessage, request } from '../api'
import { user } from '../auth'
import { dateLabel, timecode } from '../videos'
import { needsStatusFallback, processingStates } from '../video-status'
import type { ProcessingStates, Subtitles, TaskStatus, Video, VideoAi, VideoAnswer } from '../videos'

const route = useRoute()
const VideoPlayer = defineAsyncComponent(() => import('../components/VideoPlayer.vue'))
const id = Number(route.params.id)
const endpoint = `/api/videos/${id}`
const detail = ref<Video>()
const subtitles = ref<Subtitles>()
const ai = ref<VideoAi>()
const tasks = ref<TaskStatus[]>([])
const processing = ref<ProcessingStates>()
const player = ref<InstanceType<typeof VideoPlayer>>()
const time = ref(0)
const loading = ref(true)
const refreshing = ref(false)
const error = ref('')
const sectionError = ref('')
const connection = ref<'connecting' | 'live' | 'retrying'>('connecting')
const section = ref<'chapters' | 'subtitles' | 'questions'>('chapters')
const query = ref('')
const answer = ref<VideoAnswer>()
const asking = ref(false)
const questionError = ref('')
const owner = computed(() => user.value && user.value.id === detail.value?.authorId)
const questionsReady = computed(() => ai.value?.questionsReady ?? detail.value?.questionsReady)
const stillProcessing = computed(() => processing.value
  ? Object.values(processing.value).includes('PENDING')
  : Boolean(detail.value?.sourceReady && !detail.value.hlsReady) || subtitles.value?.status === 'PENDING' || ai.value?.status === 'PENDING')
const subtitleLabels = { PENDING: '字幕处理中', READY: '字幕就绪', NO_SPEECH: '无可用字幕' }
const taskTypes: Record<string, string> = {
  TRANSCODE: '视频转码',
  HLS_TRANSCODE: '视频转码',
  TRANSCRIBE: '语音转写',
  SPEECH_TRANSCRIPTION: '语音转写',
  SUMMARIZE: '摘要和章节',
  SUMMARY: '摘要和章节',
  INDEX_SUBTITLES: '字幕索引',
}
const taskStates: Record<string, string> = {
  PENDING: '等待处理',
  RUNNING: '处理中',
  SUCCEEDED: '已完成',
  SUCCESS: '已完成',
  WAIT_RETRY: '等待重试',
  FAILED: '处理失败',
  CANCELLED: '已取消',
}
let events: EventSource | undefined
let refresh: AbortController | undefined
let questionRequest: AbortController | undefined
const lifetime = new AbortController()
let retryRefresh = false
let reconnectTimer: number | undefined
let refreshTimer: number | undefined
let pollTimer: number | undefined
let reconnectAttempt = 0
let refreshAttempt = 0
let nextRefreshAt = 0
let stopped = false
let lastCheckedAt = 0
let streamOpenedAt = 0
let lastProducts = ''

function backoff(attempt: number, base = 1000) {
  const ceiling = Math.min(30000, base * 2 ** Math.min(attempt, 6))
  return ceiling * (0.5 + Math.random() * 0.5)
}

function clearRefreshTimer() {
  window.clearTimeout(refreshTimer)
  refreshTimer = undefined
}

function scheduleRefresh(delay = 250 + Math.random() * 750) {
  if (stopped || lifetime.signal.aborted || refreshTimer !== undefined) return
  refreshTimer = window.setTimeout(() => {
    refreshTimer = undefined
    void load()
  }, Math.max(delay, nextRefreshAt - Date.now()))
}

function closeEvents() {
  window.clearTimeout(reconnectTimer)
  reconnectTimer = undefined
  events?.close()
  events = undefined
}

function subscribe() {
  if (events || reconnectTimer !== undefined || stopped || lifetime.signal.aborted) return
  const source = new EventSource(`${endpoint}/events`)
  events = source
  let openedAt = 0
  connection.value = 'connecting'
  source.onopen = () => {
    if (events !== source) return
    openedAt = Date.now()
    streamOpenedAt = openedAt
    connection.value = 'live'
  }
  source.addEventListener('checked', event => {
    if (events === source && event.data === 'ok') lastCheckedAt = Date.now()
  })
  source.addEventListener('status', event => {
    if (events !== source || stopped) return
    try {
      const data = JSON.parse(event.data)
      if (!data || typeof data.hlsReady !== 'boolean' || typeof data.subtitleState !== 'string' ||
          typeof data.aiReady !== 'boolean' || typeof data.questionsReady !== 'boolean') throw new Error('Invalid status')
      lastCheckedAt = Date.now()
      const products = processingStates(data.processing)
      processing.value = products
      tasks.value = owner.value && Array.isArray(data?.tasks) ? data.tasks : []
      // Task-only progress already has its snapshot. Re-fetch content only when readiness changes.
      const current = detail.value
      const signature = JSON.stringify([data.hlsReady, data.subtitleState, data.aiReady, data.questionsReady,
        data.processing ?? null, data.videoVersion ?? null])
      if (!current || data.hlsReady !== current.hlsReady || data.subtitleState !== current.subtitleState ||
          data.aiReady !== current.aiReady || data.questionsReady !== current.questionsReady ||
          (lastProducts && signature !== lastProducts) ||
          (!lastProducts && products && ai.value && subtitles.value &&
            (products.summary !== ai.value.status || products.subtitles !== subtitles.value.status)) ||
          (!lastProducts && data.videoVersion && data.videoVersion !== current.updatedAt)) scheduleRefresh()
      lastProducts = signature
    } catch {
      scheduleRefresh()
    }
  })
  source.onerror = () => {
    if (events !== source || lifetime.signal.aborted || stopped) return
    // Close the native auto-retry loop so it cannot race our bounded, jittered reconnect timer.
    closeEvents()
    connection.value = 'retrying'
    if (openedAt && Date.now() - openedAt >= 30000) reconnectAttempt = 0
    const attempt = reconnectAttempt++
    reconnectTimer = window.setTimeout(() => {
      reconnectTimer = undefined
      subscribe()
    }, backoff(attempt))
    // EventSource does not expose 404/403. A delayed check can confirm revocation and stop reconnects.
    scheduleRefresh(backoff(attempt, 5000))
  }
}

async function load(force = false) {
  if (lifetime.signal.aborted) return
  if (force) {
    stopped = false
    nextRefreshAt = 0
    refreshAttempt = 0
    clearRefreshTimer()
  } else if (stopped) return
  else if (Date.now() < nextRefreshAt) {
    scheduleRefresh()
    return
  }
  if (refresh) {
    retryRefresh = true
    if (force) refresh.abort()
    return
  }
  refresh = new AbortController()
  clearRefreshTimer()
  const { signal } = refresh
  refreshing.value = true
  let receivedDetail = false
  try {
    const current = await request<Video>(endpoint, { signal })
    if (signal.aborted) return
    detail.value = current
    error.value = ''
    loading.value = false
    receivedDetail = true
    subscribe()
    // Do not turn one detail request into a parallel burst, or continue to AI after a subtitle 503.
    const captions = await request<Subtitles>(`${endpoint}/subtitles`, { signal })
    if (signal.aborted) return
    subtitles.value = captions
    const insight = await request<VideoAi>(`${endpoint}/ai`, { signal })
    if (signal.aborted) return
    ai.value = insight
    sectionError.value = ''
    nextRefreshAt = 0
    refreshAttempt = 0
  } catch (reason) {
    if (!signal.aborted) {
      if (reason instanceof ApiError && reason.status >= 400 && reason.status < 500 &&
          ![408, 429].includes(reason.status)) {
        detail.value = undefined
        subtitles.value = undefined
        ai.value = undefined
        tasks.value = []
        processing.value = undefined
        answer.value = undefined
        stopped = true
        closeEvents()
        clearRefreshTimer()
      } else {
        nextRefreshAt = Date.now() + backoff(refreshAttempt++, 2000)
        scheduleRefresh()
      }
      if (receivedDetail && !stopped) sectionError.value = errorMessage(reason)
      else error.value = errorMessage(reason)
    }
  } finally {
    refresh = undefined
    loading.value = false
    refreshing.value = false
    if (retryRefresh) {
      retryRefresh = false
      scheduleRefresh()
    }
  }
}

function poll() {
  if (lifetime.signal.aborted) return
  if (detail.value && needsStatusFallback(connection.value, lastCheckedAt, streamOpenedAt, Date.now())) scheduleRefresh()
  pollTimer = window.setTimeout(poll, 20000 + Math.random() * 10000)
}
pollTimer = window.setTimeout(poll, 20000 + Math.random() * 10000)

watch(() => user.value?.id, () => {
  questionRequest?.abort()
  questionRequest = undefined
  asking.value = false
  questionError.value = ''
  tasks.value = []
  processing.value = undefined
  answer.value = undefined
  detail.value = undefined
  subtitles.value = undefined
  ai.value = undefined
  error.value = ''
  sectionError.value = ''
  reconnectAttempt = 0
  lastCheckedAt = 0
  streamOpenedAt = 0
  lastProducts = ''
  closeEvents()
  void load(true)
}, { immediate: true })

async function ask() {
  const question = query.value.trim()
  if (!question || !user.value || !questionsReady.value || asking.value) return
  asking.value = true
  questionError.value = ''
  answer.value = undefined
  const operation = new AbortController()
  questionRequest = operation
  try {
    const result = await request<VideoAnswer>(`${endpoint}/questions`, { method: 'POST', json: { question }, signal: operation.signal })
    if (!operation.signal.aborted && !lifetime.signal.aborted) answer.value = result
  } catch (reason) {
    if (!operation.signal.aborted && !lifetime.signal.aborted) questionError.value = errorMessage(reason)
  } finally {
    if (questionRequest === operation) {
      asking.value = false
      questionRequest = undefined
    }
  }
}

function jump(startMs: number) {
  player.value?.seek(startMs)
}

onBeforeUnmount(() => {
  lifetime.abort()
  refresh?.abort()
  questionRequest?.abort()
  closeEvents()
  clearRefreshTimer()
  window.clearTimeout(pollTimer)
})
</script>

<template>
  <section class="section-stack">
    <RouterLink :to="owner ? '/studio' : '/'" class="back-link"><ArrowLeft aria-hidden="true" :size="18" />{{ owner ? '创作空间' : '发现' }}</RouterLink>
    <p v-if="loading" class="notice" role="status">正在读取视频…</p>
    <div v-if="error" class="notice notice-error" role="alert">
      <span>{{ error }}</span><button class="button button-quiet" :disabled="refreshing" @click="load(true)">刷新</button>
    </div>
    <template v-if="detail">
      <div class="video-heading">
        <p class="eyebrow">{{ detail.status === 'DRAFT' ? '作者预览' : 'KIRAVIDEO · 正在观看' }}</p>
        <h1>{{ detail.title }}</h1>
        <div class="card-meta">
          <span v-if="dateLabel(detail.createdAt)">{{ dateLabel(detail.createdAt) }}</span>
          <span class="badge" :class="{ 'badge-success': detail.hlsReady }">{{ detail.hlsReady ? '播放就绪' : '等待播放就绪' }}</span>
          <span class="badge">{{ subtitleLabels[detail.subtitleState] }}</span>
        </div>
      </div>
      <div class="watch-grid">
        <div class="watch-main">
          <VideoPlayer v-if="detail.hlsReady" ref="player" :video-id="id" @time="time = $event" />
          <div v-else class="empty panel player-placeholder">
            <Film aria-hidden="true" :size="38" />
            <h2>视频还未就绪</h2>
            <p>{{ processing?.hls === 'FAILED' ? '视频转码失败，等待作者处理。' : '原片上传并转码完成后，可以在这里观看。' }}</p>
            <RouterLink v-if="owner && !detail.sourceReady" :to="`/studio/${id}/upload`" class="button button-quiet">打开上传页</RouterLink>
          </div>
          <article v-if="detail.description" class="panel description">
            <h2>视频简介</h2>
            <p>{{ detail.description }}</p>
          </article>
          <section v-if="owner && tasks.length" class="panel description">
            <h2>后台任务</h2>
            <ul class="task-list">
              <li v-for="task in tasks" :key="task.id">
                <strong>{{ taskTypes[task.type] ?? task.type }}</strong>
                <span>{{ taskStates[task.status] ?? task.status }}</span>
                <small v-if="task.error">{{ task.error }}</small>
              </li>
            </ul>
          </section>
          <p v-if="stillProcessing" class="connection-note" role="status">
            <span class="dot" :class="{ 'dot-offline': connection !== 'live' }"></span>
            {{ connection === 'live' ? '状态实时更新' : '正在连接状态服务，处理中将定时检查' }}
          </p>
        </div>
        <aside class="panel insight-panel" aria-label="视频内容导航">
          <div class="insight-heading"><p class="eyebrow">VIDEO NOTES</p><h2>内容线索</h2></div>
          <div class="insight-nav" aria-label="内容分类">
            <button class="insight-tab" :aria-pressed="section === 'chapters'" @click="section = 'chapters'">
              <ListVideo aria-hidden="true" :size="16" />章节
            </button>
            <button class="insight-tab" :aria-pressed="section === 'subtitles'" @click="section = 'subtitles'">
              <Captions aria-hidden="true" :size="16" />字幕
            </button>
            <button class="insight-tab" :aria-pressed="section === 'questions'" @click="section = 'questions'">
              <MessageCircle aria-hidden="true" :size="16" />问答
            </button>
          </div>
          <p v-if="sectionError" class="field-error" role="status">{{ sectionError }}</p>
          <section v-if="section === 'chapters'" class="insight-content" aria-label="摘要与章节">
            <template v-if="ai?.status === 'READY'">
              <h3>视频摘要</h3>
              <p class="summary">{{ ai.summary }}</p>
              <h3>章节</h3>
              <ol class="jump-list">
                <li v-for="(chapter, index) in ai.chapters" :key="index">
                  <button class="jump-button" :disabled="!detail.hlsReady" @click="jump(chapter.startMs)">
                    <span class="timecode">{{ timecode(chapter.startMs) }}</span><span>{{ chapter.title }}</span>
                  </button>
                </li>
              </ol>
            </template>
            <p v-else class="insight-empty"><ListVideo aria-hidden="true" :size="24" />
              {{ detail.subtitleState === 'NO_SPEECH' || ai?.status === 'UNAVAILABLE' ? '这部视频没有可用摘要和章节。' : ai?.status === 'FAILED' ? '摘要和章节生成失败。' : '摘要和章节将在处理完成后显示。' }}
            </p>
          </section>
          <section v-else-if="section === 'subtitles'" class="insight-content" aria-label="带时间戳的字幕">
            <ol v-if="subtitles?.segments.length" class="jump-list">
              <li v-for="item in subtitles.segments" :key="item.id">
                <button class="jump-button" :class="{ 'jump-active': time >= item.startMs && time < item.endMs }"
                  :disabled="!detail.hlsReady" @click="jump(item.startMs)">
                  <span class="timecode">{{ timecode(item.startMs) }}</span><span>{{ item.text }}</span>
                </button>
              </li>
            </ol>
            <p v-else class="insight-empty"><Captions aria-hidden="true" :size="24" />
              {{ detail.subtitleState === 'NO_SPEECH' || subtitles?.status === 'UNAVAILABLE' ? '这部视频没有可用字幕。' : subtitles?.status === 'FAILED' ? '字幕生成失败。' : '字幕将在语音转写完成后显示。' }}
            </p>
          </section>
          <section v-else class="insight-content" aria-label="基于视频内容提问">
            <p v-if="!questionsReady" class="insight-empty"><MessageCircle aria-hidden="true" :size="24" />
              {{ detail.subtitleState === 'NO_SPEECH' ? '这部视频没有可用于问答的字幕。' : processing?.questions === 'FAILED' ? '问答索引处理失败。' : processing?.questions === 'UNAVAILABLE' ? '这部视频的问答服务暂不可用。' : '字幕索引准备好后，可以基于这部视频提问。' }}
            </p>
            <div v-else-if="!user" class="insight-empty">
              <p>登录后可以基于这部视频提问。</p>
              <RouterLink :to="{ name: 'login', query: { next: route.fullPath } }" class="button button-primary">去登录</RouterLink>
            </div>
            <template v-else>
              <form class="form-stack" @submit.prevent="ask">
                <label for="question">关于这部视频，你想了解什么？</label>
                <textarea id="question" v-model="query" placeholder="例如，视频里用到了哪种方法？" maxlength="500" required rows="3"></textarea>
                <button class="button button-primary" :disabled="asking || !query.trim()">
                  <Send aria-hidden="true" :size="16" />{{ asking ? '正在查找字幕证据…' : '发送问题' }}
                </button>
              </form>
              <p v-if="questionError" class="field-error" role="alert">{{ questionError }}</p>
              <div v-if="answer" class="answer-box" aria-live="polite">
                <h3>{{ answer.insufficientEvidence ? '视频内证据不足' : '回答' }}</h3>
                <p>{{ answer.answer }}</p>
                <ol v-if="answer.evidence?.length" class="jump-list">
                  <li v-for="item in answer.evidence" :key="item.id">
                    <button class="jump-button" :disabled="!detail.hlsReady" @click="jump(item.startMs)">
                      <Clock3 aria-hidden="true" :size="15" /><span class="timecode">{{ timecode(item.startMs) }}</span><span>{{ item.text }}</span>
                    </button>
                  </li>
                </ol>
              </div>
            </template>
          </section>
        </aside>
      </div>
    </template>
  </section>
</template>
