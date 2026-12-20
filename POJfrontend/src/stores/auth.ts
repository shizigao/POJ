import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { ApiError, request, requestJson } from '../api/http'
import type { LoginResponse, UserProfile } from '../api/types'
import { clearLogin, readLogin, saveLogin } from '../utils/loginStorage'

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string | null>(null)
  const user = ref<UserProfile | null>(null)
  const isAuthenticated = computed(() => token.value !== null && user.value !== null)

  function profileFor(accessToken: string, signal?: AbortSignal) {
    return requestJson<UserProfile>('/api/auth/me', {
      token: accessToken,
      signal,
      cache: 'no-store',
    })
  }

  function signOut() {
    // 401 和主动退出都经过这里。此函数永远不发网络请求。
    token.value = null
    user.value = null
    if (!clearLogin()) console.warn('无法清除本标签页的登录记录')
  }

  async function signIn(username: string, password: string, remember = false) {
    const startedAt = Date.now()
    const login = await requestJson<LoginResponse>('/api/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password }),
    })
    const profile = await profileFor(login.accessToken)

    // 两次请求都成功，再替换旧状态。不要在获取资料失败时留下半份登录。
    token.value = login.accessToken
    user.value = profile
    const expiresAt = startedAt + login.expiresIn * 1000
    if (!remember) return clearLogin()
    return saveLogin({ token: login.accessToken, expiresAt })
  }

  // 只在应用首次导航前调用。false 代表暂时无法确认，保留记录供重试。
  async function restore(): Promise<boolean> {
    const saved = readLogin()
    if (!saved) return true

    const controller = new AbortController()
    const timer = window.setTimeout(() => controller.abort(), 5000)
    try {
      const profile = await profileFor(saved.token, controller.signal)
      if (Date.now() >= saved.expiresAt) {
        signOut()
        return true
      }
      token.value = saved.token
      user.value = profile
      return true
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        // 此时 Pinia 中还没有 token，全局 401 回调会跳过，需要在这里清理。
        signOut()
        return true
      }
      return false
    } finally {
      window.clearTimeout(timer)
    }
  }

  async function logout(all = false): Promise<boolean> {
    const current = token.value
    // 即使用户在退出请求期间刷新，也不要用保存的记录重新登录。
    const cleared = clearLogin()
    if (!current) {
      signOut()
      return cleared
    }
    const controller = new AbortController()
    const timer = window.setTimeout(() => controller.abort(), 5000)
    try {
      await request(all ? '/api/auth/logout-all' : '/api/auth/logout', {
        method: 'POST',
        token: current,
        signal: controller.signal,
      })
      return cleared
    } catch (err) {
      return cleared && !all && err instanceof ApiError && err.status === 401
    } finally {
      window.clearTimeout(timer)
      if (token.value === current) signOut()
    }
  }

  return { token, user, isAuthenticated, signIn, signOut, logout, restore }
})