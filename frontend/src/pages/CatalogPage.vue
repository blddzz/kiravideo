<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { CircleUserRound, Film, Plus, Search } from '@lucide/vue'
import VideoCover from '../components/VideoCover.vue'
import { errorMessage, request } from '../api'
import { dateLabel } from '../videos'
import type { Video } from '../videos'

const route = useRoute()
const router = useRouter()
const videos = ref<Video[]>([])
const loading = ref(false)
const error = ref('')
const nextCursor = ref<number | null>(null)
let activeRequest: AbortController | undefined
const captionsOnly = computed(() => route.query.cc === '1')
const keyword = computed(() => typeof route.query.q === 'string' ? route.query.q.trim() : '')

function resetFilters() {
  void router.replace({ name: 'catalog' })
}

async function load(append = false) {
  activeRequest?.abort()
  const controller = new AbortController()
  activeRequest = controller
  const { signal } = controller
  const params = new URLSearchParams({ page: 'true', q: keyword.value, captions: String(captionsOnly.value) })
  if (append && nextCursor.value !== null) params.set('before', String(nextCursor.value))
  loading.value = true
  error.value = ''
  try {
    const response = await request<{ items: Video[]; nextCursor: number | null } | Video[]>(`/api/videos?${params}`, { signal })
    signal.throwIfAborted()
    if (Array.isArray(response)) {
      const query = keyword.value.toLocaleLowerCase()
      videos.value = response.filter(video => (!captionsOnly.value || video.subtitleReady)
        && (!query || video.title.toLocaleLowerCase().includes(query)
          || video.description?.toLocaleLowerCase().includes(query)))
      nextCursor.value = null
      return
    }
    videos.value = append ? [...videos.value, ...response.items] : response.items
    nextCursor.value = response.nextCursor
  } catch (reason) {
    if (!signal.aborted) error.value = errorMessage(reason)
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

watch([keyword, captionsOnly], () => {
  videos.value = []
  nextCursor.value = null
  void load()
}, { immediate: true })

onBeforeUnmount(() => activeRequest?.abort())
</script>

<template>
  <section class="section-stack catalog" aria-labelledby="catalog-title">
    <h1 id="catalog-title" class="visually-hidden">公开视频</h1>
    <p v-if="keyword && videos.length" class="catalog-results muted" role="status">「{{ keyword }}」 · 已显示 {{ videos.length }} 个结果</p>
    <p v-if="loading && !videos.length" class="notice" role="status">正在加载视频…</p>
    <div v-else-if="error && !videos.length" class="notice notice-error" role="alert">
      <span>{{ error }}</span><button class="button button-quiet" @click="load()">重试</button>
    </div>
    <div v-else-if="!videos.length && !keyword && !captionsOnly" class="empty catalog-empty">
      <Film aria-hidden="true" :size="32" />
      <h2>还没有公开视频</h2>
      <p>投稿转码完成并发布后，视频就会出现在这里。</p>
      <RouterLink to="/submit" class="button button-primary"><Plus aria-hidden="true" :size="18" />发布视频</RouterLink>
    </div>
    <div v-else-if="!videos.length" class="empty catalog-empty">
      <Search aria-hidden="true" :size="30" />
      <h2>没有符合条件的视频</h2>
      <button type="button" class="button button-quiet" @click="resetFilters">清除筛选</button>
    </div>
    <ul v-else class="video-grid">
      <li v-for="video in videos" :key="video.id">
        <RouterLink :to="{ name: 'video', params: { id: video.id } }" class="video-card">
          <VideoCover :video-id="video.id" :subtitle-ready="video.subtitleReady" />
          <div class="card-details">
            <span class="card-avatar"><CircleUserRound aria-hidden="true" :size="22" /></span>
            <div class="card-copy">
              <h2>{{ video.title }}</h2>
              <p v-if="video.description">{{ video.description }}</p>
              <time v-if="dateLabel(video.createdAt)" :datetime="video.createdAt">{{ dateLabel(video.createdAt) }}</time>
            </div>
          </div>
        </RouterLink>
      </li>
    </ul>
    <div v-if="videos.length && nextCursor !== null" class="actions">
      <span v-if="error" class="field-error" role="alert">{{ error }}</span>
      <button type="button" class="button button-quiet" :disabled="loading" @click="load(true)">
        {{ loading ? '正在加载…' : error ? '重试加载' : '加载更多' }}
      </button>
    </div>
  </section>
</template>
