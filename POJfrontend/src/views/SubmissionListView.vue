<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { requestJson } from '../api/http'
import type { Page, SubmissionSummary } from '../api/types'
import { useAuthStore } from '../stores/auth'
import { pageQuery, readPage } from '../utils/pageQuery'
import { submissionStatusLabel } from '../utils/submissionStatus'

const PAGE_SIZE = 20

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const result = ref<Page<SubmissionSummary> | null>(null)
const loading = ref(false)
const error = ref('')
const refreshCount = ref(0)

const page = computed(() => readPage(route.query.page))
const pageCount = computed(() =>
    Math.max(1, Math.ceil((result.value?.total ?? 0) / PAGE_SIZE)),
)
const detailQuery = computed(() =>
    page.value > 1 ? { submissionPage: String(page.value) } : {},
)

watch(
    [page, refreshCount],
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
            const data = await requestJson<Page<SubmissionSummary>>(`/api/submissions?${query}`, {
                token,
                signal: controller.signal,
                cache: 'no-store',
            })
            if (!controller.signal.aborted && auth.token === token) result.value = data
        } catch {
            if (!controller.signal.aborted && auth.token === token) {
                error.value = '提交记录加载失败，请点击刷新重试。'
            }
        } finally {
            if (!controller.signal.aborted) loading.value = false
        }
    },
    { immediate: true },
)

function changePage(nextPage: number) {
    void router.push({ name: 'submissions', query: pageQuery(nextPage) })
}
</script>

<template>
    <section aria-labelledby="submissions-title">
        <header class="submission-list-heading">
            <h1 id="submissions-title">我的提交</h1>
            <button type="button" class="secondary" :disabled="loading" @click="refreshCount++">
                刷新
            </button>
        </header>

        <div class="panel" :aria-busy="loading">
            <p v-if="loading" role="status">正在加载提交记录…</p>
            <p v-else-if="error" class="error" role="alert">{{ error }}</p>
            <template v-else-if="result">
                <div v-if="result.total === 0">
                    <p>还没有提交记录。</p>
                    <RouterLink :to="{ name: 'problems' }">去题库</RouterLink>
                </div>
                <div v-else-if="result.records.length === 0">
                    <p>这一页没有提交记录。</p>
                    <button type="button" class="secondary" @click="changePage(1)">返回第一页</button>
                </div>
                <template v-else>
                    <div class="submission-table-scroll">
                        <table class="problem-table">
                            <thead>
                                <tr>
                                    <th scope="col">提交编号</th>
                                    <th scope="col">题号</th>
                                    <th scope="col">语言</th>
                                    <th scope="col">判题状态</th>
                                    <th scope="col">提交时间</th>
                                </tr>
                            </thead>
                            <tbody>
                                <tr v-for="record in result.records" :key="record.id">
                                    <td>
                                        <RouterLink :to="{
                                            name: 'submission-detail',
                                            params: { id: record.id },
                                            query: detailQuery,
                                        }">
                                            #{{ record.id }}
                                        </RouterLink>
                                    </td>
                                    <td>
                                        <RouterLink :to="{ name: 'problem-detail', params: { id: record.problemId } }">
                                            #{{ record.problemId }}
                                        </RouterLink>
                                    </td>
                                    <td>{{ record.language }}</td>
                                    <td>{{ submissionStatusLabel(record.status) }} · {{ record.status }}</td>
                                    <td>
                                        <time :datetime="record.createdAt">{{ record.createdAt.replace('T', ' ')
                                            }}</time>
                                    </td>
                                </tr>
                            </tbody>
                        </table>
                    </div>

                    <nav class="pagination" aria-label="提交记录分页">
                        <button type="button" class="secondary" :disabled="page <= 1" @click="changePage(page - 1)">
                            上一页
                        </button>
                        <span>第 {{ page }} / {{ pageCount }} 页 · 共 {{ result.total }} 条</span>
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