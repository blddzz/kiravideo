<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { ArrowRight, CloudUpload } from '@lucide/vue'
import { errorMessage, request } from '../api'
import { loadingSession, user } from '../auth'
import type { Video } from '../videos'

const router = useRouter()
const title = ref('')
const description = ref('')
const saving = ref(false)
const error = ref('')
const cover = ref<File>()
const coverPreview = ref('')
const coverError = ref('')
const coverInput = ref<HTMLInputElement>()

function clearCover() {
  if (coverPreview.value) URL.revokeObjectURL(coverPreview.value)
  cover.value = undefined
  coverPreview.value = ''
  coverError.value = ''
  if (coverInput.value) coverInput.value.value = ''
}

function selectCover(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  if (coverPreview.value) URL.revokeObjectURL(coverPreview.value)
  cover.value = undefined
  coverPreview.value = ''
  coverError.value = ''
  if (!file) return
  if (!['image/jpeg', 'image/png'].includes(file.type) || !file.size || file.size > 2 * 1024 * 1024) {
    coverError.value = '请选择不超过 2 MiB 的 JPG 或 PNG 图片。'
    return
  }
  cover.value = file
  coverPreview.value = URL.createObjectURL(file)
}

onBeforeUnmount(clearCover)

async function createDraft() {
  if (saving.value || !user.value || coverError.value) return
  const draftTitle = title.value.trim()
  if (!draftTitle) {
    error.value = '请填写视频标题。'
    return
  }
  saving.value = true
  error.value = ''
  try {
    const video = { title: draftTitle, description: description.value.trim() }
    const form = new FormData()
    if (cover.value) {
      form.set('video', new Blob([JSON.stringify(video)], { type: 'application/json' }))
      form.set('cover', cover.value)
    }
    const draft = await request<Video>('/api/videos', { method: 'POST', ...(cover.value ? { form } : { json: video }) })
    if (router.currentRoute.value.name === 'submit') {
      await router.replace({ name: 'upload', params: { id: draft.id } })
    }
  } catch (reason) {
    error.value = errorMessage(reason)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <section class="section-stack narrow" aria-labelledby="submit-title">
    <div class="section-heading workspace-heading">
      <div>
        <p class="eyebrow">CREATOR STUDIO</p>
        <h1 id="submit-title">发布新视频</h1>
        <p>填写作品信息，再上传 MP4。转码就绪后，可以在投稿管理中发布。</p>
      </div>
    </div>
    <p v-if="loadingSession" class="notice" role="status">正在确认登录状态…</p>
    <div v-else-if="!user" class="empty panel">
      <CloudUpload aria-hidden="true" :size="32" />
      <h2>登录后投稿</h2>
      <RouterLink :to="{ name: 'login', query: { next: '/submit' } }" class="button button-primary">去登录</RouterLink>
    </div>
    <form v-else class="panel form-stack edit-card" @submit.prevent="createDraft">
      <p class="eyebrow">第 1 步，共 2 步</p>
      <h2>作品信息</h2>
      <label for="submit-title-input">视频标题</label>
      <input id="submit-title-input" v-model="title" maxlength="120" required :disabled="saving">
      <label for="submit-description">作品简介 <span class="muted">（选填）</span></label>
      <textarea id="submit-description" v-model="description" maxlength="4000" rows="4" :disabled="saving"></textarea>
      <label for="submit-cover">视频封面 <span class="muted">（选填）</span></label>
      <img v-if="coverPreview" class="submit-cover-preview" :src="coverPreview" alt="封面预览">
      <input id="submit-cover" ref="coverInput" type="file" accept="image/jpeg,image/png" :disabled="saving"
        aria-describedby="submit-cover-help" :aria-invalid="Boolean(coverError)" @change="selectCover">
      <small id="submit-cover-help">支持 JPG、PNG，最多 2 MiB，建议 16:9。留空时会自动从视频生成。</small>
      <p v-if="coverError" class="field-error" role="alert">{{ coverError }}</p>
      <button v-if="cover || coverError" type="button" class="button button-quiet" :disabled="saving" @click="clearCover">移除封面</button>
      <p v-if="error" class="field-error" role="alert">{{ error }}</p>
      <div class="actions">
        <button type="submit" class="button button-primary" :disabled="saving || Boolean(coverError)">
          {{ saving ? '正在创建草稿…' : '下一步：选择视频' }}<ArrowRight aria-hidden="true" :size="18" />
        </button>
        <RouterLink to="/studio" class="button button-quiet">查看投稿管理</RouterLink>
      </div>
    </form>
  </section>
</template>
