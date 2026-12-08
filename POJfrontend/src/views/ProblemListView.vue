<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError, requestJson } from '../api/http'
import type { Page, ProblemSummary } from '../api/types'
import { useAuthStore } from '../stores/auth'

const PAGE_SIZE = 20
const MAX_PAGE = 2_147_483_647

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const result = ref<Page<ProblemSummary> | null>(null)
const loading = ref(false)
const error = ref('')
const retryCount = ref(0)

const page = computed(() => {
  const raw = route.query.page
  if (typeof raw !== 'string' || !/^[1-9]\d*$/.test(raw)) return 1

  const value = Number(raw)
  return Number.isSafeInteger(value) && value <= MAX_PAGE ? value : 1
})

const pageCount = computed(() => {
  return Math.max(1, Math.ceil((result.value?.total ?? 0) / PAGE_SIZE))
})

watch(
  [page, retryCount],
  async ([currentPage], _previous, onCleanup) => {
    const token = auth.token
    if (!token) return

    const controller = new AbortController()
    onCleanup(() => controller.abort())

    loading.value = true
    error.value = ''
    result.value = null

    try {
      const query = new URLSearchParams({
        page: String(currentPage),
        size: String(PAGE_SIZE),
      })
      const data = await requestJson<Page<ProblemSummary>>(`/api/problems?${query}`, {
        token,
        signal: controller.signal,
      })
      if (!controller.signal.aborted) {
        result.value = data
      }
    } catch (err) {
      if (controller.signal.aborted) return

      error.value =
        err instanceof ApiError && err.status === 403
          ? '当前账号无权访问题库。'
          : '题目加载失败，请重试。'
    } finally {
      if (!controller.signal.aborted) {
        loading.value = false
      }
    }
  },
  { immediate: true },
)

function changePage(nextPage: number) {
  void router.push({
    name: 'problems',
    query: nextPage === 1 ? {} : { page: String(nextPage) },
  })
}
</script>

<template>
  <section aria-labelledby="problems-title">
    <h1 id="problems-title">题库</h1>

    <div class="panel" :aria-busy="loading">
      <p v-if="loading" role="status">正在加载题目…</p>
      <div v-else-if="error">
        <p class="error" role="alert">{{ error }}</p>
        <button type="button" class="secondary" @click="retryCount++">重试</button>
      </div>
      <template v-else-if="result">
        <p v-if="result.total === 0">暂无已发布的题目。</p>
        <template v-else-if="result.records.length === 0">
          <p>该页没有题目。</p>
          <button type="button" class="secondary" @click="changePage(1)">返回第一页</button>
        </template>
        <template v-else>
          <table class="problem-table">
            <thead>
              <tr>
                <th scope="col">题号</th>
                <th scope="col">标题</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="problem in result.records" :key="problem.id">
                <td>{{ problem.id }}</td>
                <td>
                  <RouterLink :to="{
                    name: 'problem-detail',
                    params: { id: problem.id },
                    query: page > 1 ? { page: String(page) } : {},
                  }">
                    {{ problem.title }}
                  </RouterLink>
                </td>
              </tr>
            </tbody>
          </table>
          <nav class="pagination" aria-label="题库分页">
            <button type="button" class="secondary" :disabled="page <= 1" @click="changePage(page - 1)">
              上一页
            </button>
            <span>第 {{ page }} / {{ pageCount }} 页 · 共 {{ result.total }} 题</span>
            <button type="button" class="secondary" :disabled="page >= pageCount" @click="changePage(page + 1)">
              下一页
            </button>
          </nav>
        </template>
      </template>
    </div>
  </section>
</template>