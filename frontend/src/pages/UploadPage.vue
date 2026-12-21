<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { ArrowLeft, CheckCircle2, CloudUpload, FileVideo, Pause } from '@lucide/vue'
import { ApiError, errorMessage, request } from '../api'
import { loadingSession, user } from '../auth'
import { fingerprint, newRequestKey, readDuration, readResume, saveResume, sendMissingParts } from '../upload'
import type { ResumeRecord, UploadLimits, UploadSession } from '../upload'
import { timecode, type Video } from '../videos'

const route = useRoute()
const videoId = Number(route.params.id)
const video = ref<Video>()
const limits = ref<UploadLimits>()
const session = ref<UploadSession>()
const resume = ref<ResumeRecord | null>(null)
const selected = ref<File>()
const fileInput = ref<HTMLInputElement>()
const error = ref('')
const message = ref('')
const phase = ref('')
const progress = ref(0)
const loading = ref(false)
const busy = ref(false)
let operation: AbortController | undefined
let lookup: AbortController | undefined
let polling: number | undefined
let checking = false
const storageKey = computed(() => `kiravideo:upload:${user.value?.id}:${videoId}`)
const processing = computed(() => ['INITIALIZING', 'MERGING'].includes(session.value?.status ?? ''))
const completed = computed(() => session.value?.status === 'COMPLETED' || video.value?.sourceReady || video.value?.hlsReady)
const fileLimit = computed(() => limits.value && `${(limits.value.maxBytes / 1048576).toLocaleString('zh-CN')} MiB`)
const durationLimit = computed(() => limits.value && timecode(limits.value.maxDurationSeconds * 1000))
const statuses: Record<UploadSession['status'], string> = {
  INITIALIZING: '正在创建上传会话',
  UPLOADING: '可以继续上传',
  MERGING: '正在合并分片',
  COMPLETED: '上传完成',
  CANCELLED: '会话已取消',
  EXPIRED: '会话已过期',
  FAILED: '会话失败',
}

function persist(record: ResumeRecord | null) {
  resume.value = record
  if (!saveResume(storageKey.value, record)) message.value = '浏览器禁止保存会话，刷新页面后可能无法找回续传进度。'
}

function acceptSession(updated: UploadSession) {
  session.value = updated
  error.value = ''
  if (['CANCELLED', 'EXPIRED', 'FAILED'].includes(updated.status)) {
    error.value = `${statuses[updated.status]}，可以重新开始上传。`
    persist(null)
  } else if (updated.status === 'COMPLETED') {
    persist(null)
  } else if (resume.value) {
    persist({ ...resume.value, id: updated.id })
  }
}

async function loadSavedProgress(upload: UploadSession, signal?: AbortSignal, refresh = false) {
  if (upload.status !== 'UPLOADING') return
  try {
    const snapshot = await request<{ confirmedBytes: number }>(
      `/api/uploads/${upload.id}/progress${refresh ? '?refresh=true' : ''}`, { signal },
    )
    if (!signal?.aborted && !busy.value && session.value?.id === upload.id && session.value.status === 'UPLOADING') {
      progress.value = snapshot.confirmedBytes / upload.fileSize
    }
  } catch {
    // Progress is optional. Resuming always requests a fresh parts list.
  }
}

async function load(signal: AbortSignal) {
  if (!user.value) return
  loading.value = true
  error.value = ''
  resume.value = readResume(storageKey.value)
  try {
    const [detail, configured] = await Promise.all([
      request<Video>(`/api/videos/${videoId}`, { signal }),
      request<UploadLimits>('/api/uploads/limits', { signal }),
    ])
    signal.throwIfAborted()
    if (detail.authorId !== user.value?.id) throw new Error('只有作者可以上传该作品的原片。')
    limits.value = configured
    video.value = detail
    if (detail.sourceReady || detail.hlsReady) {
      if (resume.value) persist(null)
    } else if (resume.value?.id !== undefined) {
      try {
        const previous = await request<UploadSession>(`/api/uploads/${resume.value.id}`, { signal })
        signal.throwIfAborted()
        acceptSession(previous)
        void loadSavedProgress(previous, signal)
      } catch (reason) {
        if (!(reason instanceof ApiError) || reason.status !== 404 || signal.aborted) throw reason
        persist(null)
        message.value = '原上传会话已失效，可以重新开始上传。'
      }
    }
  } catch (reason) {
    if (!signal.aborted) error.value = errorMessage(reason)
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

watch(() => user.value?.id, () => {
  lookup?.abort()
  operation?.abort()
  video.value = undefined
  limits.value = undefined
  session.value = undefined
  resume.value = null
  selected.value = undefined
  progress.value = 0
  loading.value = false
  error.value = ''
  message.value = ''
  lookup = new AbortController()
  void load(lookup.signal)
}, { immediate: true })

async function checkProcessing() {
  if (!session.value || !processing.value || busy.value || checking) return
  const signal = lookup?.signal
  checking = true
  try {
    const previous = await request<UploadSession>(`/api/uploads/${session.value.id}`, { signal })
    if (!signal?.aborted && !busy.value) {
      const needsParts = session.value?.status === 'MERGING' && previous.status === 'UPLOADING'
      acceptSession(previous)
      if (needsParts) message.value = '合并前发现缺失分片。继续上传可补齐缺失分片。'
    }
  } catch (reason) {
    if (!signal?.aborted && !busy.value) error.value = errorMessage(reason)
  } finally {
    checking = false
  }
}

watch(processing, active => {
  clearInterval(polling)
  if (active) polling = window.setInterval(() => void checkProcessing(), 3000)
})

function selectFile(event: Event) {
  selected.value = (event.target as HTMLInputElement).files?.[0]
  error.value = ''
  message.value = ''
  if (!resume.value) progress.value = 0
}

async function startUpload() {
  const file = selected.value
  const configured = limits.value
  if (!file || !configured || busy.value) return
  error.value = ''
  message.value = ''
  if (!/\.mp4$/i.test(file.name) || !file.size || file.size > configured.maxBytes) {
    error.value = `请选择非空的 MP4 文件，大小不能超过 ${fileLimit.value}。`
    return
  }
  const controller = new AbortController()
  const viewSignal = lookup?.signal
  operation = controller
  const { signal } = controller
  busy.value = true
  try {
    phase.value = '检查视频'
    if (await readDuration(file, signal) > configured.maxDurationSeconds) throw new Error(`视频时长不能超过 ${durationLimit.value}。`)
    phase.value = '计算文件指纹'
    const hash = await fingerprint(file, signal, fraction => { progress.value = fraction })
    progress.value = 0
    const previous = resume.value
    if (previous && (previous.fileSize !== file.size || previous.sha256 !== hash)) {
      throw new Error('重选的文件与原片指纹不匹配，请选择原来的文件，或取消原上传会话后重新开始。')
    }
    const record = previous ?? { requestKey: newRequestKey(), fileSize: file.size, sha256: hash }
    persist(record)
    phase.value = '连接上传会话'
    const created = await request<UploadSession>(`/api/videos/${videoId}/uploads`, {
      method: 'POST',
      json: { requestKey: record.requestKey, fileSize: record.fileSize, sha256: record.sha256 },
      signal,
    })
    signal.throwIfAborted()
    acceptSession(created)
    if (created.status !== 'UPLOADING') return
    if (created.fileSize !== file.size || created.sha256 !== hash || !Number.isSafeInteger(created.partSize) || created.partSize < 1) {
      throw new Error('上传会话与文件不匹配，请刷新页面后重试。')
    }
    phase.value = '传输缺失的分片'
    await sendMissingParts(created, file, signal, bytes => { progress.value = bytes / file.size })
    phase.value = '提交合并'
    const merged = await request<UploadSession>(`/api/uploads/${created.id}/complete`, {
      method: 'POST', signal, headers: { Prefer: 'respond-async' },
    })
    signal.throwIfAborted()
    acceptSession(merged)
  } catch (reason) {
    if (signal.aborted) {
      if (!viewSignal?.aborted) message.value = '上传已暂停。继续上传时会重新检查已传分片。'
    } else if (reason instanceof ApiError && reason.status === 409 && reason.body && typeof reason.body === 'object'
      && 'status' in reason.body && typeof reason.body.status === 'string' && Object.hasOwn(statuses, reason.body.status)) {
      const updated = reason.body as UploadSession
      acceptSession(updated)
      if (updated.missingParts?.length) error.value = `仍缺少分片 ${updated.missingParts.join('、')}，继续上传可补齐缺失分片。`
    } else {
      error.value = errorMessage(reason)
    }
  } finally {
    phase.value = ''
    busy.value = false
    operation = undefined
    if (signal.aborted && !viewSignal?.aborted && session.value) {
      void loadSavedProgress(session.value, viewSignal, true)
    }
  }
}

async function cancelUpload() {
  if (busy.value) return
  if (session.value?.status === 'COMPLETED') return
  busy.value = true
  error.value = ''
  const signal = lookup?.signal
  try {
    let id = resume.value?.id
    if (resume.value && id === undefined) {
      const { requestKey, fileSize, sha256 } = resume.value
      const found = await request<UploadSession>(`/api/videos/${videoId}/uploads`, { method: 'POST', json: { requestKey, fileSize, sha256 }, signal })
      signal?.throwIfAborted()
      acceptSession(found)
      id = found.id
    }
    if (id !== undefined) await request(`/api/uploads/${id}`, { method: 'DELETE', signal })
    signal?.throwIfAborted()
    persist(null)
    session.value = undefined
    selected.value = undefined
    if (fileInput.value) fileInput.value.value = ''
    progress.value = 0
    message.value = '上传会话已取消。'
  } catch (reason) {
    if (!signal?.aborted) error.value = errorMessage(reason)
  } finally {
    busy.value = false
  }
}

onBeforeUnmount(() => {
  lookup?.abort()
  operation?.abort()
  clearInterval(polling)
})
</script>

<template>
  <section class="section-stack narrow">
    <RouterLink to="/studio" class="back-link"><ArrowLeft aria-hidden="true" :size="18" />投稿管理</RouterLink>
    <div class="section-heading workspace-heading">
      <div><p class="eyebrow">第 2 步，共 2 步</p><h1>上传原片</h1><p v-if="video">{{ video.title }}</p></div>
    </div>
    <p v-if="loading || loadingSession" class="notice" role="status">正在读取作品与上传会话…</p>
    <div v-if="error" class="notice notice-error" role="alert">{{ error }}</div>
    <div v-if="message" class="notice" role="status">{{ message }}</div>
    <div v-if="!loadingSession && !user" class="empty panel">
      <h2>登录后上传原片</h2>
      <RouterLink :to="{ name: 'login', query: { next: route.fullPath } }" class="button button-primary">去登录</RouterLink>
    </div>
    <div v-else-if="video && completed" class="empty panel upload-complete">
      <CheckCircle2 aria-hidden="true" :size="40" />
      <h2>原片已确认</h2>
      <p>{{ video.hlsReady ? '视频已可播放。' : '后台正在处理视频。你可以前往预览页查看进度。' }}</p>
      <RouterLink :to="`/videos/${video.id}`" class="button button-primary">打开作品预览</RouterLink>
    </div>
    <div v-else-if="video && !loading" class="panel upload-panel">
      <div class="section-heading">
        <h2>选择 MP4 视频</h2>
        <span v-if="session" class="badge">{{ statuses[session.status] }}</span>
      </div>
      <p class="muted">单个文件最大 {{ fileLimit }}，时长不超过 {{ durationLimit }}。中断后重新选择相同文件即可续传。</p>
      <form class="form-stack" @submit.prevent="startUpload">
        <label class="upload-picker">
          <CloudUpload aria-hidden="true" :size="42" />
          <strong>选择本地文件</strong>
          <input ref="fileInput" type="file" accept="video/mp4,.mp4" :disabled="busy || processing" @change="selectFile">
        </label>
        <p v-if="selected" class="selected-file"><FileVideo aria-hidden="true" :size="19" />{{ selected.name }} · {{ (selected.size / 1048576).toFixed(1) }} MiB</p>
        <div v-if="phase || progress > 0" class="progress-stack">
          <label for="upload-progress">{{ phase || '已确认分片' }} <span>{{ Math.round(progress * 100) }}%</span></label>
          <progress id="upload-progress" :value="progress" max="1"></progress>
        </div>
        <p v-if="processing" class="notice" role="status">{{ session && statuses[session.status] }}。此页面会自动检查进度。</p>
        <div class="actions">
          <button type="submit" class="button button-primary" :disabled="!selected || busy || processing">
            {{ resume ? '继续上传' : '开始上传' }}
          </button>
          <button v-if="busy && operation" type="button" class="button button-quiet" @click="operation.abort()">
            <Pause aria-hidden="true" :size="17" />暂停上传
          </button>
          <button v-if="resume && !busy" type="button" class="button button-danger" @click="cancelUpload">取消上传会话</button>
        </div>
      </form>
    </div>
  </section>
</template>
