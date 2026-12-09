<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError, requestJson } from '../api/http'
import type { AdminProblemSummary, Page } from '../api/types'
import { useAuthStore } from '../stores/auth'
import { adminProblemQuery, problemStatusLabel, readProblemStatus } from '../utils/adminProblem'
import { readPage } from '../utils/pageQuery'

const PAGE_SIZE = 20

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const result = ref<Page<AdminProblemSummary> | null>(null)
const loading = ref(false)
const error = ref('')
const retryCount = ref(0)

const page = computed(() => readPage(route.query.page))
const status = computed(() => readProblemStatus(route.query.status))
const pageCount = computed(() => Math.max(1, Math.ceil((result.value?.total ?? 0) / PAGE_SIZE)))

watch(
    [page, status, retryCount],
    async ([currentPage, currentStatus], _previous, onCleanup) => {
        const token = auth.token
        if (!token) return

        const controller = new AbortController()
        onCleanup(() => controller.abort())

        result.value = null
        error.value = ''
        loading.value = true

        try {
            const query = new URLSearchParams({ page: String(currentPage), size: String(PAGE_SIZE) })
            if (currentStatus) query.set('status', currentStatus)

            const data = await requestJson<Page<AdminProblemSummary>>(`/api/admin/problems?${query}`, {
                token,
                signal: controller.signal,
                cache: 'no-store',
            })
            if (!controller.signal.aborted && auth.token === token) result.value = data
        } catch (err) {
            if (controller.signal.aborted || auth.token !== token) return

            error.value =
                err instanceof ApiError && err.status === 403
                    ? '当前登录凭据没有题目管理权限。'
                    : '题目列表加载失败，请重试。'
        } finally {
            if (!controller.signal.aborted) loading.value = false
        }
    },
    { immediate: true },
)

function changeStatus(event: Event) {
    const select = event.target as HTMLSelectElement
    void router.push({
        name: 'admin-problems',
        query: adminProblemQuery(1, readProblemStatus(select.value)),
    })
}

function changePage(nextPage: number) {
    void router.push({ name: 'admin-problems', query: adminProblemQuery(nextPage, status.value) })
}
</script>

<template>
    <section class="workbench" aria-labelledby="admin-problems-title">
        <header class="submission-list-heading">
            <h1 id="admin-problems-title">题目管理</h1>
            <RouterLink class="admin-action-link" :to="{ name: 'admin-problem-new' }">新建题目</RouterLink>
        </header>

        <div class="panel" :aria-busy="loading">
            <div class="admin-filter">
                <label for="problem-status">状态</label>
                <select id="problem-status" :value="status ?? ''" @change="changeStatus">
                    <option value="">全部</option>
                    <option value="DRAFT">草稿</option>
                    <option value="PUBLISHED">已发布</option>
                </select>
            </div>

            <p v-if="loading" role="status">正在加载题目…</p>
            <div v-else-if="error">
                <p class="error" role="alert">{{ error }}</p>
                <button type="button" class="secondary" @click="retryCount++">重试</button>
            </div>
            <template v-else-if="result">
                <p v-if="result.total === 0">没有符合条件的题目。</p>
                <div v-else-if="result.records.length === 0">
                    <p>这一页没有题目。</p>
                    <button type="button" class="secondary" @click="changePage(1)">返回第一页</button>
                </div>
                <template v-else>
                    <div class="submission-table-scroll">
                        <table class="problem-table">
                            <thead>
                                <tr>
                                    <th scope="col">题号</th>
                                    <th scope="col">标题</th>
                                    <th scope="col">状态</th>
                                    <th scope="col">更新时间</th>
                                </tr>
                            </thead>
                            <tbody>
                                <tr v-for="problem in result.records" :key="problem.id">
                                    <td>{{ problem.id }}</td>
                                    <td>
                                        <RouterLink :to="{
                                            name: 'admin-problem-detail',
                                            params: { id: problem.id },
                                            query: adminProblemQuery(page, status),
                                        }">
                                            {{ problem.title }}
                                        </RouterLink>
                                    </td>
                                    <td>{{ problemStatusLabel(problem.status) }}</td>
                                    <td><time :datetime="problem.updatedAt">{{ problem.updatedAt.replace('T', ' ')
                                            }}</time></td>
                                </tr>
                            </tbody>
                        </table>
                    </div>

                    <nav class="pagination" aria-label="管理题目分页">
                        <button type="button" class="secondary" :disabled="page <= 1" @click="changePage(page - 1)">
                            上一页
                        </button>
                        <span>第 {{ page }} / {{ pageCount }} 页 · 共 {{ result.total }} 题</span>
                        <button type="button" class="secondary" :disabled="page >= pageCount"
                            @click="changePage(page + 1)">
                            下一页
                        </button>
                    </nav>
                </template>
            </template>
        </div>
    </section>
</template>