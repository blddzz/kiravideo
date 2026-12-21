<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { Clapperboard, Eye, Plus, RefreshCw, Trash2, Upload } from '@lucide/vue'
import { errorMessage, request } from '../api'
import { loadingSession, user } from '../auth'
import { dateLabel } from '../videos'
import type { Video } from '../videos'

const videos = ref<Video[]>([])
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const editing = ref<Video | null>(null)
const title = ref('')
const description = ref('')
const confirmDialog = ref<HTMLDialogElement>()
const pendingDelete = ref<Video | null>(null)
const draftCount = computed(() => videos.value.filter(video => video.status === 'DRAFT').length)
const publishedCount = computed(() => videos.value.length - draftCount.value)

async function load() {
  const owner = user.value?.id
  if (owner === undefined) return
  loading.value = true
  error.value = ''
  try {
    const current = await request<Video[]>('/api/me/videos')
    if (owner === user.value?.id) videos.value = current
  } catch (reason) {
    error.value = errorMessage(reason)
  } finally {
    loading.value = false
  }
}

watch(user, () => { videos.value = []; void load() }, { immediate: true })

function edit(video: Video) {
  editing.value = video
  title.value = video.title
  description.value = video.description ?? ''
  error.value = ''
  notice.value = ''
}

function updateVideo(updated: Video) {
  videos.value = videos.value.map(video => video.id === updated.id ? updated : video)
}

async function save() {
  const target = editing.value
  if (!target) return
  if (!title.value.trim()) {
    error.value = '请填写视频标题。'
    return
  }
  busy.value = true
  error.value = ''
  try {
    const json = { title: title.value.trim(), description: description.value.trim() }
    updateVideo(await request<Video>(`/api/videos/${target.id}`, { method: 'PATCH', json }))
    notice.value = '作品资料已保存。'
    editing.value = null
  } catch (reason) {
    error.value = errorMessage(reason)
  } finally {
    busy.value = false
  }
}

async function changeVisibility(video: Video) {
  const publishing = video.status === 'DRAFT'
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const updated = await request<Video>(`/api/videos/${video.id}/${publishing ? 'publish' : 'unpublish'}`, { method: 'POST' })
    updateVideo(updated)
    notice.value = publishing ? '作品已发布。' : '作品已下架。'
  } catch (reason) {
    error.value = errorMessage(reason)
  } finally {
    busy.value = false
  }
}

function promptDelete(video: Video) {
  pendingDelete.value = video
  confirmDialog.value?.showModal()
}

async function remove() {
  const video = pendingDelete.value
  if (!video) return
  confirmDialog.value?.close()
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await request(`/api/videos/${video.id}`, { method: 'DELETE' })
    videos.value = videos.value.filter(item => item.id !== video.id)
    notice.value = '作品已删除。'
  } catch (reason) {
    error.value = errorMessage(reason)
  } finally {
    busy.value = false
    pendingDelete.value = null
  }
}
</script>

<template>
  <section class="section-stack">
    <div class="section-heading workspace-heading">
      <div><p class="eyebrow">CREATOR STUDIO</p><h1>投稿管理</h1><p>管理草稿、查看处理进度，并发布已就绪的作品。</p></div>
      <RouterLink v-if="user" to="/submit" class="button button-primary">
        <Plus aria-hidden="true" :size="19" />新建投稿
      </RouterLink>
    </div>
    <p v-if="loadingSession" class="notice" role="status">正在确认登录状态…</p>
    <div v-else-if="!user" class="empty panel">
      <Clapperboard aria-hidden="true" :size="30" />
      <h2>登录后管理作品</h2>
      <RouterLink :to="{ name: 'login', query: { next: '/studio' } }" class="button button-primary">去登录</RouterLink>
    </div>
    <template v-else>
      <div class="studio-counts">
        <div class="panel stat"><span>我的作品</span><strong>{{ videos.length }}</strong></div>
        <div class="panel stat"><span>公开发布</span><strong>{{ publishedCount }}</strong></div>
        <div class="panel stat"><span>草稿</span><strong>{{ draftCount }}</strong></div>
      </div>
      <div v-if="error" class="notice notice-error" role="alert">{{ error }}</div>
      <div v-if="notice" class="notice notice-success" role="status">{{ notice }}</div>
      <form v-if="editing" class="panel form-stack edit-card" @submit.prevent="save">
        <h2>编辑作品资料</h2>
        <label for="video-title">视频标题</label>
        <input id="video-title" v-model="title" maxlength="120" required>
        <label for="video-description">作品简介</label>
        <textarea id="video-description" v-model="description" maxlength="4000" rows="4"></textarea>
        <div class="actions">
          <button type="submit" class="button button-primary" :disabled="busy">
            {{ busy ? '保存中…' : '保存' }}
          </button>
          <button type="button" class="button button-quiet" :disabled="busy" @click="editing = null">取消</button>
        </div>
      </form>
      <div class="section-heading">
        <h2>作品列表</h2>
        <button class="button button-quiet" :disabled="busy || loading" @click="load">
          <RefreshCw aria-hidden="true" :size="16" />{{ loading ? '刷新中…' : '刷新状态' }}
        </button>
      </div>
      <div v-if="!videos.length && !loading" class="empty panel">
        <Clapperboard aria-hidden="true" :size="30" /><h3>创建第一部作品</h3>
        <p>先填写作品资料，再上传 MP4 文件。转码就绪后可以发布。</p>
      </div>
      <ul v-else class="studio-list">
        <li v-for="video in videos" :key="video.id" class="studio-row panel">
          <div class="studio-row-details">
            <h3>{{ video.title }}</h3>
            <div class="card-meta">
              <span class="badge" :class="{ 'badge-success': video.status === 'PUBLISHED' }">{{ video.status === 'PUBLISHED' ? '已发布' : '草稿' }}</span>
              <span>{{ video.hlsReady ? '播放就绪' : '等待播放就绪' }}</span>
              <span v-if="dateLabel(video.updatedAt)">更新于 {{ dateLabel(video.updatedAt) }}</span>
            </div>
          </div>
          <div class="actions studio-actions">
            <RouterLink :to="`/videos/${video.id}`" class="button button-quiet"><Eye aria-hidden="true" :size="17" />预览</RouterLink>
            <RouterLink v-if="!video.sourceReady && !video.hlsReady" :to="`/studio/${video.id}/upload`" class="button button-quiet"><Upload aria-hidden="true" :size="17" />上传</RouterLink>
            <button class="button button-quiet" :disabled="busy" @click="edit(video)">编辑</button>
            <button class="button button-quiet" :disabled="busy || (video.status === 'DRAFT' && !video.hlsReady)" @click="changeVisibility(video)">
              {{ video.status === 'PUBLISHED' ? '下架' : '发布' }}
            </button>
            <button class="button button-icon button-danger" :aria-label="`删除作品 ${video.title}`" :disabled="busy" @click="promptDelete(video)">
              <Trash2 aria-hidden="true" :size="17" />
            </button>
          </div>
        </li>
      </ul>
    </template>
    <dialog ref="confirmDialog" class="panel confirm-dialog" aria-labelledby="delete-title">
      <h2 id="delete-title">删除作品</h2>
      <p>确定删除「{{ pendingDelete?.title }}」？该作品将从站点移除。</p>
      <div class="actions">
        <button class="button button-quiet" autofocus @click="confirmDialog?.close()">取消</button>
        <button class="button button-danger" @click="remove">确认删除</button>
      </div>
    </dialog>
  </section>
</template>
