<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { Captions, CircleUserRound, Clapperboard, House, LogOut, Menu, Play, Search, Video } from '@lucide/vue'
import { errorMessage } from './api'
import { loadingSession, loadSession, signOut, user } from './auth'

const route = useRoute()
const router = useRouter()
const sessionError = ref('')
const signingOut = ref(false)
const navigationOpen = ref(true)
const searchInput = ref('')
const captionsOnly = computed(() => route.name === 'catalog' && route.query.cc === '1')

watch(() => route.name === 'catalog' ? route.query.q : undefined, query => {
  searchInput.value = typeof query === 'string' ? query : ''
}, { immediate: true })

function search() {
  const query = searchInput.value.trim()
  void router.push({ name: 'catalog', query: { q: query || undefined, cc: captionsOnly.value ? '1' : undefined } })
}

function toggleCaptions() {
  const q = route.name === 'catalog' ? route.query.q : undefined
  void router.push({ name: 'catalog', query: { q, cc: captionsOnly.value ? undefined : '1' } })
}

async function refreshSession() {
  sessionError.value = ''
  try {
    await loadSession()
  } catch (error) {
    sessionError.value = errorMessage(error)
  }
}

async function logout() {
  signingOut.value = true
  sessionError.value = ''
  try {
    await signOut()
    await router.push('/')
  } catch (error) {
    sessionError.value = errorMessage(error)
  } finally {
    signingOut.value = false
  }
}

void refreshSession()
</script>

<template>
  <a class="skip-link" href="#main-content">跳到内容</a>
  <header class="site-header">
    <div class="header-inner">
      <div class="header-brand">
        <button type="button" class="header-icon" aria-label="主导航" aria-controls="site-navigation"
          :aria-expanded="navigationOpen" @click="navigationOpen = !navigationOpen">
          <Menu aria-hidden="true" :size="23" />
        </button>
        <RouterLink to="/" class="wordmark" aria-label="KiraVideo 首页">
          <span class="brand-icon"><Play aria-hidden="true" :size="16" fill="currentColor" /></span>
          <span>KiraVideo</span>
        </RouterLink>
      </div>
      <form class="header-search" role="search" @submit.prevent="search">
        <input v-model="searchInput" type="search" aria-label="搜索视频标题或简介" placeholder="搜索">
        <button type="submit" aria-label="搜索"><Search aria-hidden="true" :size="21" /></button>
      </form>
      <div class="header-account">
        <RouterLink to="/submit" class="submit-link" aria-label="投稿"
          :class="{ 'submit-active': route.name === 'upload' }">
          <Video aria-hidden="true" :size="22" /><span>投稿</span>
        </RouterLink>
        <template v-if="user">
          <span class="account-name"><CircleUserRound aria-hidden="true" :size="18" /><span>{{ user.username }}</span></span>
          <button class="header-icon" aria-label="退出登录" :disabled="signingOut" @click="logout">
            <LogOut aria-hidden="true" :size="18" />
          </button>
        </template>
        <RouterLink v-else-if="!loadingSession && route.name !== 'login' && route.name !== 'register'"
          :to="{ name: 'login', query: { next: route.fullPath } }"
          class="button button-quiet">登录</RouterLink>
      </div>
    </div>
  </header>
  <div class="app-frame" :class="{ 'navigation-collapsed': !navigationOpen }">
    <nav v-show="navigationOpen" id="site-navigation" class="site-nav" aria-label="主导航">
      <RouterLink to="/" class="nav-link"><House aria-hidden="true" :size="23" />首页</RouterLink>
      <button type="button" class="nav-link" :aria-pressed="captionsOnly" @click="toggleCaptions">
        <Captions aria-hidden="true" :size="23" />带字幕
      </button>
      <RouterLink to="/studio" class="nav-link">
        <Clapperboard aria-hidden="true" :size="23" />投稿管理
      </RouterLink>
    </nav>
    <main id="main-content" class="page-shell" :class="{ 'catalog-shell': route.name === 'catalog' }" tabindex="-1">
      <div v-if="sessionError" class="notice notice-error" role="alert">
        <span>账号连接异常。{{ sessionError }}</span>
        <button class="button button-quiet" @click="refreshSession">重试</button>
      </div>
      <RouterView :key="route.path" />
    </main>
  </div>
</template>
