<script setup lang="ts">
import { RouterLink, RouterView, useRouter } from 'vue-router'
import { useAuthStore } from './stores/auth'

const auth = useAuthStore()
const router = useRouter()

function logout() {
  auth.signOut()
  void router.replace({ name: 'login' })
}
</script>

<template>
  <header class="site-header">
    <nav class="header-inner" aria-label="主导航">
      <RouterLink class="brand" :to="{ name: 'problems' }">POJ</RouterLink>

      <template v-if="auth.user">
        <RouterLink :to="{ name: 'problems' }">题库</RouterLink>
        <RouterLink :to="{ name: 'submissions' }">我的提交</RouterLink>
        <RouterLink v-if="auth.user.role === 'ADMIN'" :to="{ name: 'admin-problems' }">
          题目管理
        </RouterLink>
        <div class="account">
          <span>{{ auth.user.nickname || auth.user.username }}</span>
          <button type="button" class="secondary" @click="logout">退出登录</button>
        </div>
      </template>
    </nav>
  </header>

  <main class="page-shell">
    <RouterView />
  </main>
</template>