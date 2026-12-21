import { ref } from 'vue'
import { request } from './api'

export interface User {
  id: number
  username: string
}

export const user = ref<User | null>(null)
export const loadingSession = ref(true)

export async function loadSession() {
  try {
    user.value = await request<User | null>('/api/auth/me')
  } finally {
    loadingSession.value = false
  }
}

export async function signIn(username: string, password: string, register: boolean) {
  const json = { username, password }
  if (register) await request('/api/auth/register', { method: 'POST', json })
  user.value = await request<User>('/api/auth/login', { method: 'POST', json })
  await loadSession()
}

export async function signOut() {
  await request('/api/auth/logout', { method: 'POST' })
  user.value = null
  await loadSession()
}
