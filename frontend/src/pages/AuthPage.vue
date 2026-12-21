<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { ArrowRight, CircleUserRound } from '@lucide/vue'
import { errorMessage } from '../api'
import { signIn, user } from '../auth'

const route = useRoute()
const router = useRouter()
const registering = computed(() => route.name === 'register')
const username = ref('')
const password = ref('')
const error = ref('')
const saving = ref(false)
const nextPage = computed(() => {
  const target = route.query.next
  if (typeof target !== 'string' || !target.startsWith('/') || target.startsWith('//')) return '/studio'
  const resolved = router.resolve(target)
  return ['catalog', 'video', 'studio', 'submit', 'upload'].includes(String(resolved.name)) ? resolved.fullPath : '/studio'
})

async function submit() {
  if (new TextEncoder().encode(password.value).length > 72) {
    error.value = '密码过长，请将 UTF-8 编码长度控制在 72 字节以内。'
    return
  }
  saving.value = true
  error.value = ''
  try {
    await signIn(username.value.trim(), password.value, registering.value)
    await router.replace(nextPage.value)
  } catch (reason) {
    error.value = errorMessage(reason)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <section class="auth-layout">
    <div class="auth-intro">
      <p class="eyebrow"><span class="dot"></span> KIRAVIDEO ID</p>
      <h1>{{ registering ? '创建你的创作空间。' : '欢迎回来。' }}</h1>
      <p>登录后可以管理作品，也能针对正在观看的视频提问。</p>
    </div>
    <div class="panel auth-card">
      <CircleUserRound aria-hidden="true" :size="30" />
      <h2>{{ registering ? '注册' : '登录' }}</h2>
      <template v-if="user">
        <p>当前账号为 <strong>{{ user.username }}</strong>。</p>
        <RouterLink :to="nextPage" class="button button-primary">继续<ArrowRight aria-hidden="true" :size="17" /></RouterLink>
      </template>
      <form v-else class="form-stack" @submit.prevent="submit">
        <label for="username">用户名</label>
        <input id="username" v-model="username" autocomplete="username" required minlength="3" maxlength="32" pattern="[A-Za-z0-9_]+" aria-describedby="username-hint">
        <small id="username-hint">3–32 位字母、数字或下划线。</small>
        <label for="password">密码</label>
        <input id="password" v-model="password" type="password" :autocomplete="registering ? 'new-password' : 'current-password'" required minlength="8">
        <p v-if="error" class="field-error" role="alert">{{ error }}</p>
        <button class="button button-primary" :disabled="saving">
          {{ saving ? '请稍候…' : registering ? '注册并登录' : '登录' }}<ArrowRight aria-hidden="true" :size="17" />
        </button>
        <RouterLink :to="{ name: registering ? 'login' : 'register', query: route.query }" class="text-link">
          {{ registering ? '已有账号？登录' : '还没有账号？注册' }}
        </RouterLink>
      </form>
    </div>
  </section>
</template>
