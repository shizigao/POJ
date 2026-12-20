<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from '../api/http'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const username = ref('')
const password = ref('')
const remember = ref(false)
const submitting = ref(false)
const error = ref('')

async function submit() {
  if (submitting.value) return

  error.value = ''
  submitting.value = true

  try {
    try {
      const stored = await auth.signIn(username.value.trim(), password.value, remember.value)
      if (!stored) {
        window.alert('登录成功，但浏览器未能更新本地记录。请检查站点存储权限。')
      }
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        error.value = '用户名或密码错误，请重试。'
      } else if (err instanceof ApiError && err.status === 400) {
        error.value = '请检查用户名和密码格式。'
      } else {
        error.value = '暂时无法登录，请确认后端已启动后重试。'
      }
      return
    }

    const redirect = route.query.redirect
    const canReturn =
      typeof redirect === 'string' &&
      redirect.startsWith('/') &&
      !redirect.startsWith('//') &&
      !redirect.includes('\\') &&
      router.resolve(redirect).meta.requiresAuth === true

    await router.replace(canReturn ? redirect : { name: 'problems' })
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <section class="login-panel panel" aria-labelledby="login-title">
    <h1 id="login-title">登录 POJ</h1>
    <p v-if="route.query.reason === 'expired'" class="notice" role="status">
      登录已失效，请重新登录。
    </p>
    <p v-else-if="route.query.registered === '1'" class="notice" role="status">
      注册成功，请用新账号登录。
    </p>

    <form class="login-form" @submit.prevent="submit">
      <label for="username">用户名</label>
      <input id="username" v-model="username" autocomplete="username" required />

      <label for="password">密码</label>
      <input id="password" v-model="password" type="password" autocomplete="current-password" required />

      <label class="remember-option">
        <input v-model="remember" type="checkbox" />
        在本标签页刷新后保持登录（本次登录最多 30 分钟）
      </label>

      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <button type="submit" :disabled="submitting">
        {{ submitting ? '登录中…' : '登录' }}
      </button>
    </form>
    <p>
      还没有账号？
      <RouterLink :to="{ name: 'register', query: { redirect: route.query.redirect } }">
        注册
      </RouterLink>
    </p>
  </section>
</template>