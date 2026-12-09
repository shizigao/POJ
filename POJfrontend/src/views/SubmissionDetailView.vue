<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { ApiError, requestJson } from '../api/http'
import type { SubmissionDetail, SubmissionStatus } from '../api/types'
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

function isInProgress(value: SubmissionStatus | undefined) {
    return value === 'PENDING' || value === 'RUNNING'
}

watch(
    [submissionId, retryCount],
    ([id], _oldValues, onCleanup) => {
        const token = auth.token
        if (!token) return

        const controller = new AbortController()
        let timer: number | undefined

        onCleanup(() => {
            controller.abort()
            if (timer !== undefined) window.clearTimeout(timer)
        })

        if (detail.value?.submission.id !== id) detail.value = null
        loading.value = detail.value === null
        error.value = ''

        const refresh = async () => {
            if (controller.signal.aborted || auth.token !== token) return

            try {
                const data = await requestJson<SubmissionDetail>(
                    `/api/submissions/${encodeURIComponent(id)}`,
                    { token, signal: controller.signal },
                )
                if (controller.signal.aborted || auth.token !== token) return

                detail.value = data
                if (isInProgress(data.submission.status)) {
                    timer = window.setTimeout(() => void refresh(), POLL_DELAY_MS)
                }
            } catch (err) {
                if (controller.signal.aborted || auth.token !== token) return

                if (err instanceof ApiError && (err.status === 404 || err.status === 400)) {
                    detail.value = null
                    error.value = '该提交不存在或当前账号无法查看。'
                } else {
                    error.value = '暂时无法获取结果。请点击重试。'
                }
            } finally {
                if (!controller.signal.aborted) loading.value = false
            }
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
