<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { ApiError, request, requestJson } from '../api/http'
import type { AdminProblemDetail } from '../api/types'
import { useAuthStore } from '../stores/auth'
import { adminProblemQuery, problemStatusLabel, readProblemStatus } from '../utils/adminProblem'
import { readPage } from '../utils/pageQuery'

const auth = useAuthStore()
const route = useRoute()

const detail = ref<AdminProblemDetail | null>(null)
const loading = ref(false)
const loadError = ref('')
const retryCount = ref(0)
const publishing = ref(false)
const publishError = ref('')
let publishController: AbortController | undefined

const problemId = computed(() =>
    typeof route.params.id === 'string' ? route.params.id : '',
)
const listQuery = computed(() =>
    adminProblemQuery(readPage(route.query.page), readProblemStatus(route.query.status)),
)

watch(
    [problemId, retryCount],
    async ([id], _previous, onCleanup) => {
        const token = auth.token
        if (!token) return

        const controller = new AbortController()
        onCleanup(() => {
            controller.abort()
            publishController?.abort()
        })

        detail.value = null
        loadError.value = ''
        publishError.value = ''
        publishing.value = false
        loading.value = true

        try {
            const data = await requestJson<AdminProblemDetail>(`/api/admin/problems/${encodeURIComponent(id)}`, {
                token,
                signal: controller.signal,
                cache: 'no-store',
            })
            if (!controller.signal.aborted && auth.token === token) detail.value = data
        } catch (err) {
            if (controller.signal.aborted || auth.token !== token) return

            if (err instanceof ApiError && (err.status === 404 || err.status === 400)) {
                loadError.value = '题目不存在。'
            } else if (err instanceof ApiError && err.status === 403) {
                loadError.value = '当前登录凭据没有题目管理权限。'
            } else {
                loadError.value = '题目详情加载失败，请重试。'
            }
        } finally {
            if (!controller.signal.aborted) loading.value = false
        }
    },
    { immediate: true },
)

async function publish() {
    const token = auth.token
    const current = detail.value
    const routeId = problemId.value
    if (!token || !current || current.status !== 'DRAFT' || publishing.value) return
    if (!window.confirm('发布后，普通用户将看到题面和公开样例。确认发布？')) return

    const controller = new AbortController()
    publishController = controller
    publishError.value = ''
    publishing.value = true

    try {
        const id = encodeURIComponent(current.problem.id)
        await request(`/api/admin/problems/${id}/publish`, {
            method: 'POST',
            token,
            signal: controller.signal,
        })
        if (controller.signal.aborted || auth.token !== token || problemId.value !== routeId) return

        detail.value = { ...current, status: 'PUBLISHED' }
    } catch (err) {
        if (controller.signal.aborted || auth.token !== token) return

        publishError.value =
            err instanceof ApiError && err.status === 403
                ? '当前登录凭据没有发布题目的权限。'
                : '未确认发布结果，请重新加载题目后核对状态。'
    } finally {
        if (publishController === controller) {
            publishController = undefined
            publishing.value = false
        }
    }
}
</script>

<template>
    <section class="workbench" aria-labelledby="admin-detail-title">
        <RouterLink :to="{ name: 'admin-problems', query: listQuery }">返回题目管理</RouterLink>

        <div v-if="loading" class="panel">
            <h1 id="admin-detail-title">管理详情</h1>
            <p role="status">正在加载题目…</p>
        </div>
        <div v-else-if="loadError" class="panel">
            <h1 id="admin-detail-title">管理详情</h1>
            <p class="error" role="alert">{{ loadError }}</p>
            <button type="button" class="secondary" @click="retryCount++">重试</button>
        </div>

        <template v-else-if="detail">
            <article class="panel">
                <h1 id="admin-detail-title">{{ detail.problem.title }}</h1>
                <p class="task-meta" role="status">
                    题号 {{ detail.problem.id }} · {{ problemStatusLabel(detail.status) }}
                    · {{ detail.problem.timeLimitMs }} ms · {{ detail.problem.memoryLimitMb }} MiB
                </p>

                <div class="admin-actions">
                    <RouterLink v-if="detail.status === 'DRAFT' && !publishing" :to="{
                        name: 'admin-problem-edit',
                        params: { id: detail.problem.id },
                        query: listQuery,
                    }">
                        编辑草稿
                    </RouterLink>
                    <button v-if="detail.status === 'DRAFT'" type="button" :disabled="publishing" @click="publish">
                        {{ publishing ? '发布中…' : '发布题目' }}
                    </button>
                    <RouterLink v-else :to="{ name: 'problem-detail', params: { id: detail.problem.id } }">
                        查看普通详情
                    </RouterLink>
                </div>
                <div v-if="publishError">
                    <p class="error" role="alert">{{ publishError }}</p>
                    <button type="button" class="secondary" @click="retryCount++">重新加载题目</button>
                </div>

                <h2>题目描述</h2>
                <p class="task-text">{{ detail.problem.statement }}</p>
                <h2>输入说明</h2>
                <p class="task-text">{{ detail.problem.inputDescription }}</p>
                <h2>输出说明</h2>
                <p class="task-text">{{ detail.problem.outputDescription }}</p>
            </article>

            <section class="panel" aria-labelledby="admin-cases-title">
                <h2 id="admin-cases-title">完整测试用例</h2>
                <article v-for="item in detail.testCases" :key="item.caseNo" class="admin-test-case">
                    <h3>用例 {{ item.caseNo }} · {{ item.sample ? '公开样例' : '隐藏用例' }}</h3>
                    <p>输入</p>
                    <pre class="code-block">{{ item.input }}</pre>
                    <p>标准输出</p>
                    <pre class="code-block">{{ item.expectedOutput }}</pre>
                </article>
            </section>
        </template>
    </section>
</template>