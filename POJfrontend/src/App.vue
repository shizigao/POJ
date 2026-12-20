<script setup lang="ts">
import { RouterLink, RouterView, useRouter } from 'vue-router'
import { useAuthStore } from './stores/auth'
import { ref } from 'vue'

const auth = useAuthStore()
const router = useRouter()

const leaving = ref(false)

async function logout(all: boolean) {
  if (leaving.value) return
  if (all && !window.confirm('确定退出该账号的全部登录吗？')) return
  leaving.value = true
  try {
    const confirmed = await auth.logout(all)
    if (!confirmed) {
      window.alert('本页已退出，但未能确认服务端撤销结果。其他设备或旧令牌可能仍可使用。')
    }
    if (!auth.token) await router.replace({ name: 'login' })
  } finally {
    leaving.value = false
  }
}

</script>

<template>
  <header class="site-header">
    <nav class="header-inner" aria-label="主导航">
      <RouterLink class="brand" :to="{ name: 'problems' }">POJ</RouterLink>

      <template v-if="auth.user">
        <RouterLink :to="{ name: 'problems' }">题库</RouterLink>
        <RouterLink :to="{ name: 'submissions' }">我的提交</RouterLink>
        <RouterLink :to="{ name: 'rankings' }">排行榜</RouterLink>
        <RouterLink v-if="auth.user.role === 'ADMIN'" :to="{ name: 'admin-problems' }">
          题目管理
        </RouterLink>
        <div class="account">
          <span>{{ auth.user.nickname || auth.user.username }}</span>
          <button type="button" class="secondary" :disabled="leaving" @click="logout(false)">
            退出登录
          </button>
          <button type="button" class="secondary" :disabled="leaving" @click="logout(true)">
            退出全部登录
          </button>
        </div>
      </template>
    </nav>
  </header>

  <main class="page-shell">
    <RouterView />
  </main>
</template>