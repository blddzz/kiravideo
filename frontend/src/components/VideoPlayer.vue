<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import Hls, { ErrorTypes } from 'hls.js/light'
import { RefreshCw } from '@lucide/vue'
import { ApiError, errorMessage, request } from '../api'
import type { PlaybackSession } from '../videos'

const props = defineProps<{ videoId: number }>()
const emit = defineEmits<{ time: [milliseconds: number] }>()
const video = ref<HTMLVideoElement>()
const hls = shallowRef<Hls>()
const levels = ref<{ height: number; bitrate: number }[]>([])
const quality = ref(-1)
const activeHeight = ref(0)
const qualityOptions = computed(() => levels.value.map((level, index) => ({ level, index })).reverse())
const loading = ref(true)
const error = ref('')
const native = ref(false)
const supported = computed(() => native.value || Hls.isSupported())
let access: AbortController | undefined
let refreshTimer: number | undefined
let expiresAt = 0
let refreshAt = 0
let lastRefresh = 0
let pendingSeek: number | undefined
let resumePlay = false

function stopSource() {
  hls.value?.destroy()
  hls.value = undefined
  const media = video.value
  if (media) {
    media.pause()
    media.removeAttribute('src')
    media.load()
  }
}

function applyPendingSeek() {
  const media = video.value
  if (!media || media.readyState < HTMLMediaElement.HAVE_METADATA || !Number.isFinite(media.duration)) return
  if (pendingSeek !== undefined) {
    media.currentTime = Math.min(pendingSeek, media.duration)
    pendingSeek = undefined
  }
  if (resumePlay) {
    resumePlay = false
    void media.play().catch(() => undefined)
  }
}

function seek(milliseconds: number) {
  if (!Number.isFinite(milliseconds)) return
  const media = video.value
  pendingSeek = Math.max(0, milliseconds / 1000)
  if (media?.readyState) applyPendingSeek()
}

function qualityLabel(level: { height: number; bitrate: number }) {
  return level.height > 0 ? `${level.height}p` : `${Math.round(level.bitrate / 1000)} kbps`
}

defineExpose({ seek })

function attach(playlistUrl: string) {
  const media = video.value
  if (!media) return
  const manualHeight = levels.value[quality.value]?.height
  const previousHeight = activeHeight.value
  stopSource()
  if (native.value) {
    media.src = playlistUrl
    return
  }
  levels.value = []
  const client = new Hls({ autoStartLoad: false })
  hls.value = client
  let recoveredMedia = false
  client.on(Hls.Events.MANIFEST_PARSED, (_event, data) => {
    levels.value = data.levels
    quality.value = data.levels.findIndex(level => level.height === manualHeight)
    const previous = previousHeight > 0 ? data.levels.findIndex(level => level.height === previousHeight) : -1
    client.startLevel = quality.value >= 0 ? quality.value : previous >= 0 ? previous : data.levels.length - 1
    if (quality.value >= 0) client.loadLevel = quality.value
    client.startLoad(pendingSeek ?? -1)
  })
  client.on(Hls.Events.LEVEL_SWITCHED, (_event, data) => {
    activeHeight.value = levels.value[data.level]?.height ?? 0
  })
  client.on(Hls.Events.ERROR, (_event, data) => {
    const status = data.response?.code
    if (data.type === ErrorTypes.NETWORK_ERROR && ([401, 403].includes(status ?? 0) || Date.now() >= expiresAt)) {
      if (refreshAfterPlaybackError()) return
    }
    if (!data.fatal) return
    if (data.type === ErrorTypes.MEDIA_ERROR && !recoveredMedia) {
      recoveredMedia = true
      client.recoverMediaError()
      return
    }
    error.value = '播放遇到错误，请重试。'
  })
  client.attachMedia(media)
  client.loadSource(playlistUrl)
}

async function loadPlayback() {
  const media = video.value
  if (access || !media || !supported.value) return
  access = new AbortController()
  const { signal } = access
  loading.value = true
  error.value = ''
  clearTimeout(refreshTimer)
  try {
    const session = await request<PlaybackSession>(`/api/videos/${props.videoId}/playback`, { signal })
    const nextExpiry = Date.parse(session.expiresAt)
    if (!Number.isFinite(nextExpiry) || nextExpiry <= Date.now()) throw new Error('播放链接已过期，请重试。')
    if (pendingSeek === undefined) pendingSeek = media.currentTime
    resumePlay = !media.paused && !media.ended
    expiresAt = nextExpiry
    lastRefresh = Date.now()
    const lifetime = expiresAt - lastRefresh
    refreshAt = expiresAt - Math.min(15000, lifetime / 4)
    attach(session.playlistUrl)
    refreshTimer = window.setTimeout(() => {
      if (!media.paused && !media.ended) void loadPlayback()
    }, Math.max(0, refreshAt - Date.now()))
  } catch (reason) {
    if (signal.aborted) return
    error.value = errorMessage(reason)
    if (reason instanceof ApiError && [401, 403, 404].includes(reason.status)) stopSource()
  } finally {
    loading.value = false
    access = undefined
  }
}

function refreshAfterPlaybackError() {
  if (access) return true
  if (Date.now() - lastRefresh < Math.min(5000, (expiresAt - lastRefresh) / 2)) return false
  void loadPlayback()
  return true
}

function onMediaError() {
  if (!native.value || !video.value?.getAttribute('src')) return
  if (refreshAt && Date.now() >= refreshAt && refreshAfterPlaybackError()) return
  error.value = '浏览器无法播放当前视频，请重试。'
}

function onPlay() {
  if (refreshAt && Date.now() >= refreshAt) void loadPlayback()
}

function changeQuality() {
  if (hls.value) hls.value.nextLevel = quality.value
}

onMounted(() => {
  native.value = !Hls.isSupported() && Boolean(video.value?.canPlayType('application/vnd.apple.mpegurl'))
  if (supported.value) void loadPlayback()
  else {
    loading.value = false
    error.value = '此浏览器不支持 HLS 播放，请使用支持 HLS 或媒体源扩展的浏览器。'
  }
})

onBeforeUnmount(() => {
  access?.abort()
  clearTimeout(refreshTimer)
  stopSource()
})
</script>

<template>
  <div class="player-stack">
    <div class="player-frame">
      <video
        ref="video" controls playsinline preload="metadata" crossorigin="anonymous" aria-label="视频播放器"
        @loadedmetadata="applyPendingSeek"
        @durationchange="applyPendingSeek"
        @timeupdate="emit('time', (video?.currentTime ?? 0) * 1000)"
        @play="onPlay"
        @error="onMediaError"
      ></video>
    </div>
    <div v-if="error" class="notice notice-error" role="alert">
      <span>{{ error }}</span>
      <button v-if="supported" class="button button-quiet" :disabled="loading" @click="loadPlayback">
        <RefreshCw aria-hidden="true" :size="16" />重新播放
      </button>
    </div>
    <div v-else class="player-meta">
      <span v-if="loading" role="status">正在获取播放链接…</span>
      <span v-else>视频点播</span>
      <label v-if="levels.length > 1" class="quality-control">
        清晰度
        <select v-model.number="quality" @change="changeQuality">
          <option :value="-1">{{ activeHeight ? `自动 · ${activeHeight}p` : '自动' }}</option>
          <option v-for="{ level, index } in qualityOptions" :key="index" :value="index">{{ qualityLabel(level) }}</option>
        </select>
      </label>
      <span v-else-if="native && !loading">清晰度由浏览器自动选择</span>
    </div>
  </div>
</template>
