<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { ApiError, requestJson } from '../api/http'
import type { SubmissionDetail } from '../api/types'
import { watchSubmission, inProgress as isInProgress } from '../api/submissionEvents'
import { useAuthStore } from '../stores/auth'
import { pageQuery, readPage } from '../utils/pageQuery'
import { submissionStatusLabel } from '../utils/submissionStatus'

const POLL_DELAY_MS = 1500

const auth = useAuthStore()
const route = useRoute()

const detail = ref<SubmissionDetail | null>(null)
const loading = ref(false)
const error = ref('')
const retryCount = ref(0)

const submissionId = computed(() =>
    typeof route.params.id === 'string' ? route.params.id : '',
)
const listQuery = computed(() => ({ page: route.query.page }))
const submissionListQuery = computed(() => pageQuery(readPage(route.query.submissionPage)))
const status = computed(() => detail.value?.submission.status)

const connection = ref('')

watch(
    [submissionId, retryCount, () => auth.token],
    ([id, , token], _oldValues, onCleanup) => {
      detail.value = null
      error.value = ''
      connection.value = ''
      loading.value = false
      if (!token || !id) return

      const controller = new AbortController()
      const signal = controller.signal
      const current = () => !signal.aborted && auth.token === token
      let timer: number | undefined
      let failures = 0
      onCleanup(() => {
        controller.abort()
        window.clearTimeout(timer)
      })

      async function refresh() {
        if (!current() || !token) return
        loading.value = detail.value === null
        try {
          // 初次进入、断线重连和降级轮询统一走这次权威查询。
          const data = await requestJson<SubmissionDetail>(
              `/api/submissions/${encodeURIComponent(id)}`,
              { token, signal, cache: 'no-store' },
          )
          if (!current()) return
          detail.value = data
        } catch (err) {
          if (!current()) return
          if (err instanceof ApiError && (err.status === 404 || err.status === 400)) {
            detail.value = null
            error.value = '该提交不存在或当前账号无法查看。'
          } else {
            error.value = '暂时无法查询提交，请点击重试。'
          }
          return
        } finally {
          if (current()) loading.value = false
        }

        if (!isInProgress(detail.value.submission.status)) return

        if (failures >= 3) {
          connection.value = '实时连接暂不可用，每 5 秒查询一次。'
          timer = window.setTimeout(() => void refresh(), 5000)
          return
        }

        connection.value = '正在连接实时判题服务…'
        const started = Date.now()
        try {
          await watchSubmission(id, token, signal, next => {
            if (!current() || !detail.value) return
            detail.value.submission.status = next
            connection.value = '实时连接已建立，等待判题完成。'
          })
        } catch (err) {
          if (!current()) return
          if (err instanceof ApiError && err.status === 404) {
            detail.value = null
            error.value = '该提交不存在或当前账号无法查看。'
            return
          }
          // 其他流错误和未到终态的正常 EOF 都走下面的补查。
        }
        if (!current() || !isInProgress(detail.value?.submission.status)) return

        // 持续超过 30 秒的连接结束视为正常轮换，不累计成连续短失败。
        failures = Date.now() - started >= 30000 ? 0 : failures + 1
        const delay = failures >= 3 ? 5000 : failures === 2 ? 2000 : 1000
        connection.value = failures >= 3
            ? '实时连接暂不可用，每 5 秒查询一次。'
            : '连接中断，正在准备补查…'
        timer = window.setTimeout(() => void refresh(), delay)
      }

      void refresh()
    },
    { immediate: true },
)
</script>

<template>
    <section class="workbench" aria-labelledby="submission-title">
        <nav class="result-links" aria-label="提交详情导航">
            <RouterLink :to="{ name: 'submissions', query: submissionListQuery }">返回我的提交</RouterLink>
            <RouterLink :to="{ name: 'problems', query: listQuery }">返回题库</RouterLink>
            <RouterLink v-if="detail" :to="{
                name: 'problem-detail',
                params: { id: detail.submission.problemId },
                query: listQuery,
            }">
                返回题目
            </RouterLink>
        </nav>

        <div class="panel" :aria-busy="loading">
            <h1 id="submission-title">提交 #{{ submissionId }}</h1>
            <p v-if="loading" role="status">正在读取提交…</p>
            <div v-if="error">
                <p class="error" role="alert">{{ error }}</p>
                <button type="button" class="secondary" @click="retryCount++">重试</button>
            </div>

            <template v-if="detail && status">
                <p class="judge-status" role="status">
                    {{ submissionStatusLabel(status) }} · {{ status }}
                </p>
                <p class="task-meta">
                    {{ detail.submission.language }} · {{ detail.submission.createdAt.replace('T', ' ') }}
                </p>
                <p v-if="isInProgress(status) && !error">判题完成后会自动更新。</p>

                <h2>提交的源代码</h2>
                <pre class="code-block"><code>{{ detail.sourceCode }}</code></pre>
            </template>
        </div>
    </section>
</template>
