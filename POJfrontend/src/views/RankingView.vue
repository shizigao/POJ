<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { ApiError, requestJson } from '../api/http'
import type { Ranking } from '../api/types'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const choices = [10, 20, 50, 100]
const limit = computed(() => {
  const raw = route.query.limit
  return choices.find(n => String(n) === raw) ?? 10
})

const board = ref<Ranking | null>(null)
const loading = ref(false)
const error = ref('')
const refreshCount = ref(0)

function changeLimit(n: number) {
  if (n === limit.value) return
  void router.push({
    name: 'rankings',
    query: n === 10 ? {} : { limit: String(n) },
  })
}

watch(
  [limit, refreshCount, () => auth.token],
  async ([n, , token], _previous, onCleanup) => {
    board.value = null
    error.value = ''
    loading.value = false
    if (!token) return

    const controller = new AbortController()
    onCleanup(() => controller.abort())
    const current = () => !controller.signal.aborted && auth.token === token
    loading.value = true
    try {
      const data = await requestJson<Ranking>(`/api/rankings?limit=${n}`, {
        token,
        signal: controller.signal,
        cache: 'no-store',
      })
      if (current()) board.value = data
    } catch (err) {
      // 401 由 main.ts 的全局处理器接管。过时请求不能改动新页面。
      if (!current() || (err instanceof ApiError && err.status === 401)) return
      error.value = err instanceof ApiError && err.status === 503
        ? '排行榜暂时不可用，请稍后重试。'
        : '加载排行榜失败，请检查网络后重试。'
    } finally {
      if (current()) loading.value = false
    }
  },
  { immediate: true },
)
</script>

<template>
  <section aria-labelledby="rank-title">
    <header class="submission-list-heading">
      <h1 id="rank-title">通过题数排行榜</h1>
      <button type="button" class="secondary" :disabled="loading" @click="refreshCount++">
        {{ loading ? '加载中…' : '刷新' }}
      </button>
    </header>
    <p class="notice">每道题首次 AC 计 1 题。同分按用户 ID 从大到小排列，榜单缓存约 30 秒。</p>

    <div class="rank-options" role="group" aria-label="显示人数">
      <button v-for="n in choices" :key="n" type="button"
        :class="{ secondary: limit !== n }" :aria-pressed="limit === n"
        @click="changeLimit(n)">
        前 {{ n }} 名
      </button>
    </div>

    <div class="panel" :aria-busy="loading">
      <p v-if="loading" role="status">正在获取排名…</p>
      <p v-else-if="error" class="error" role="alert">{{ error }}</p>
      <template v-else-if="board">
        <div class="rank-summary">
          <strong>我的成绩</strong>
          <span v-if="board.me">第 {{ board.me.rank }} 名 · 通过 {{ board.me.solved }} 题</span>
          <span v-else>暂未上榜，通过第一道题后就能获得名次。</span>
          <RouterLink :to="{ name: 'problems' }">去题库</RouterLink>
        </div>

        <p v-if="board.top.length === 0" class="notice">目前还没有用户通过题目。</p>
        <div v-else class="submission-table-scroll">
          <table class="problem-table rank-table">
            <thead>
              <tr>
                <th scope="col">名次</th>
                <th scope="col">用户</th>
                <th scope="col">通过题数</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in board.top" :key="row.userId"
                :class="{ 'rank-self': row.userId === auth.user?.id }">
                <td><span :class="{ 'rank-medal': row.rank <= 3 }">{{ row.rank }}</span></td>
                <td>
                  {{ row.displayName }}
                  <strong v-if="row.userId === auth.user?.id">（我）</strong>
                </td>
                <td>{{ row.solved }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
    </div>
  </section>
</template>

<style scoped>
.rank-options, .rank-summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.65rem;
  margin-bottom: 1rem;
}
.rank-summary {
  padding: 1rem;
  border-radius: 10px;
  background: #edf6f1;
  color: #164c3c;
}
.rank-summary a { margin-inline-start: auto; }
.rank-table { font-variant-numeric: tabular-nums; }
.rank-table th:first-child { width: 4.5rem; }
.rank-table td:nth-child(2) { overflow-wrap: anywhere; }
.rank-table :is(th, td):last-child { text-align: right; white-space: nowrap; }
.rank-table th:last-child { width: 6rem; }
.rank-self { background: #f1f8f5; color: #15533f; }
.rank-medal {
  display: inline-grid;
  place-items: center;
  width: 1.7rem;
  height: 1.7rem;
  border-radius: 50%;
  background: #ffedbf;
  color: #714700;
  font-weight: bold;
}
</style>