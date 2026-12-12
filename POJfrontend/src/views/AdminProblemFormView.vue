<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { RouteLocationRaw } from 'vue-router'
import { ApiError, request, requestJson } from '../api/http'
import type {
    AdminProblemDetail,
    CreateProblemRequest,
    CreateProblemTestCase,
    ProblemCreated,
} from '../api/types'
import { useAuthStore } from '../stores/auth'
import { adminProblemQuery, readProblemStatus } from '../utils/adminProblem'
import { readPage } from '../utils/pageQuery'

type CaseField = CreateProblemTestCase & { key: number }

const props = defineProps<{ mode: 'create' | 'edit' }>()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

let nextCaseKey = 0
let saveController: AbortController | undefined

function newCase(sample: boolean): CaseField {
    return { key: ++nextCaseKey, sample, input: '', expectedOutput: '' }
}

function emptyDraft() {
    return {
        title: '',
        statement: '',
        inputDescription: '',
        outputDescription: '',
        timeLimitMs: 1000 as number | '',
        memoryLimitMb: 128 as number | '',
        testCases: [newCase(true), newCase(false)],
    }
}

const draft = reactive(emptyDraft())
const loading = ref(false)
const loadError = ref('')
const retryCount = ref(0)
const saving = ref(false)
const error = ref('')
const editLocked = ref(false)

const editing = computed(() => props.mode === 'edit')
const problemId = computed(() => (typeof route.params.id === 'string' ? route.params.id : ''))
const listQuery = computed(() =>
    adminProblemQuery(readPage(route.query.page), readProblemStatus(route.query.status)),
)
const backTo = computed<RouteLocationRaw>(() =>
    editing.value
        ? { name: 'admin-problem-detail', params: { id: problemId.value }, query: listQuery.value }
        : { name: 'admin-problems' },
)

watch(
    [() => props.mode, problemId, retryCount],
    async ([mode, id], _previous, onCleanup) => {
        const controller = new AbortController()
        onCleanup(() => {
            controller.abort()
            saveController?.abort()
        })

        Object.assign(draft, emptyDraft())
        loading.value = false
        loadError.value = ''
        saving.value = false
        error.value = ''
        editLocked.value = false

        const token = auth.token
        if (mode === 'create' || !token) return

        loading.value = true
        try {
            const data = await requestJson<AdminProblemDetail>(
                `/api/admin/problems/${encodeURIComponent(id)}`,
                { token, signal: controller.signal, cache: 'no-store' },
            )
            if (controller.signal.aborted || auth.token !== token) return

            if (data.status !== 'DRAFT') {
                loadError.value = '这道题已经发布，请返回题目详情。'
                return
            }

            const { title, statement, inputDescription, outputDescription, timeLimitMs, memoryLimitMb } =
                data.problem
            Object.assign(draft, {
                title,
                statement,
                inputDescription,
                outputDescription,
                timeLimitMs,
                memoryLimitMb,
                // 使用管理详情的完整用例，保留隐藏用例和原有空白。
                testCases: data.testCases.map(({ sample, input, expectedOutput }) => ({
                    ...newCase(sample),
                    input,
                    expectedOutput,
                })),
            })
        } catch (err) {
            if (controller.signal.aborted || auth.token !== token) return

            if (err instanceof ApiError && (err.status === 404 || err.status === 400)) {
                loadError.value = '题目不存在。'
            } else if (err instanceof ApiError && err.status === 403) {
                loadError.value = '当前账号无权读取这道题目。'
            } else {
                loadError.value = '草稿加载失败，请重试。'
            }
        } finally {
            if (!controller.signal.aborted) loading.value = false
        }
    },
    { immediate: true },
)

function inRange(value: number | '', min: number, max: number): value is number {
    return typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max
}

async function saveDraft() {
    const token = auth.token
    if (!token || saving.value || loading.value || loadError.value || editLocked.value) return

    error.value = ''
    const { title, statement, inputDescription, outputDescription, timeLimitMs, memoryLimitMb } = draft
    if (![title, statement, inputDescription, outputDescription].every(value => value.trim())) {
        error.value = '请填写标题、题目描述、输入说明和输出说明。'
        return
    }
    if (!inRange(timeLimitMs, 100, 10000) || !inRange(memoryLimitMb, 16, 1024)) {
        error.value = '请检查时间和内存限制。'
        return
    }
    if (!draft.testCases.some(item => item.sample) || !draft.testCases.some(item => !item.sample)) {
        error.value = '至少需要一个公开样例和一个隐藏用例。'
        return
    }

    const payload: CreateProblemRequest = {
        title: title.trim(),
        statement,
        inputDescription,
        outputDescription,
        timeLimitMs,
        memoryLimitMb,
        testCases: draft.testCases.map(({ sample, input, expectedOutput }) => ({
            sample,
            input,
            expectedOutput,
        })),
    }

    const mode = props.mode
    const currentId = problemId.value
    const returnQuery = mode === 'edit' ? listQuery.value : { status: 'DRAFT' }
    if (mode === 'edit' && !currentId) return

    const controller = new AbortController()
    saveController = controller
    saving.value = true

    const options = {
        token,
        signal: controller.signal,
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
    }

    try {
        let savedId = currentId
        if (mode === 'edit') {
            // PUT 成功返回 204，没有 JSON 响应体。
            await request(`/api/admin/problems/${encodeURIComponent(currentId)}`, {
                ...options,
                method: 'PUT',
            })
        } else {
            const created = await requestJson<ProblemCreated>('/api/admin/problems', {
                ...options,
                method: 'POST',
            })
            savedId = created.id
        }
        if (controller.signal.aborted || auth.token !== token) return
        if (props.mode !== mode || problemId.value !== currentId) return

        await router.replace({
            name: 'admin-problem-detail',
            params: { id: savedId },
            query: returnQuery,
        })
    } catch (err) {
        if (controller.signal.aborted || auth.token !== token) return

        if (err instanceof ApiError && err.status === 409) {
            editLocked.value = true
            error.value = '这道题已被发布，修改未保存。你可以复制当前输入，再返回详情核对。'
        } else if (err instanceof ApiError && err.status === 400) {
            error.value = '题目内容不符合要求，请检查填写的数据。'
        } else if (err instanceof ApiError && err.status === 403) {
            error.value = '当前账号无权保存题目。'
        } else if (err instanceof ApiError && err.status === 404) {
            error.value = '题目不存在，无法保存。'
        } else {
            error.value = '未收到保存成功的确认，请先到题目管理核对，再决定是否重试。'
        }
    } finally {
        if (saveController === controller) {
            saveController = undefined
            saving.value = false
        }
    }
}
</script>

<template>
    <section class="workbench" aria-labelledby="problem-create-title">
        <RouterLink :to="backTo">{{ editing ? '返回题目详情' : '返回题目管理' }}</RouterLink>
        <h1 id="problem-create-title">{{ editing ? '编辑草稿' : '新建题目' }}</h1>

        <p v-if="loading" class="panel" role="status">正在加载草稿…</p>
        <div v-else-if="loadError" class="panel">
            <p class="error" role="alert">{{ loadError }}</p>
            <button type="button" class="secondary" @click="retryCount++">重新加载</button>
        </div>
        <form v-else class="panel admin-form" @submit.prevent="saveDraft">

            <fieldset class="admin-fields" :disabled="saving">
                <legend>题目信息</legend>

                <label for="draft-title">题目标题</label>
                <input id="draft-title" v-model="draft.title" type="text" maxlength="120" required />

                <label for="statement">题目描述</label>
                <textarea id="statement" v-model="draft.statement" rows="6" maxlength="12000" required></textarea>

                <label for="input-description">输入说明</label>
                <textarea id="input-description" v-model="draft.inputDescription" rows="3" maxlength="12000"
                    required></textarea>

                <label for="output-description">输出说明</label>
                <textarea id="output-description" v-model="draft.outputDescription" rows="3" maxlength="12000"
                    required></textarea>

                <div class="admin-limits">
                    <div>
                        <label for="time-limit">时间限制（ms）</label>
                        <input id="time-limit" v-model.number="draft.timeLimitMs" type="number" min="100" max="10000"
                            step="1" required />
                    </div>
                    <div>
                        <label for="memory-limit">内存限制（MiB）</label>
                        <input id="memory-limit" v-model.number="draft.memoryLimitMb" type="number" min="16" max="1024"
                            step="1" required />
                    </div>
                </div>
            </fieldset>

            <fieldset class="admin-fields" :disabled="saving">
                <legend>测试用例</legend>
                <section v-for="(item, index) in draft.testCases" :key="item.key" class="admin-test-case">
                    <h2>用例 {{ index + 1 }}</h2>
                    <label class="admin-checkbox">
                        <input v-model="item.sample" type="checkbox" />
                        作为公开样例展示
                    </label>

                    <label :for="'case-input-' + item.key">输入</label>
                    <textarea :id="'case-input-' + item.key" v-model="item.input" rows="3" maxlength="20000"
                        spellcheck="false"></textarea>

                    <label :for="'case-output-' + item.key">标准输出</label>
                    <textarea :id="'case-output-' + item.key" v-model="item.expectedOutput" rows="3" maxlength="20000"
                        spellcheck="false"></textarea>

                    <button type="button" class="secondary" :disabled="draft.testCases.length <= 2"
                        @click="draft.testCases.splice(index, 1)">
                        删除此用例
                    </button>
                </section>

                <button type="button" class="secondary" :disabled="draft.testCases.length >= 20"
                    @click="draft.testCases.push(newCase(false))">
                    添加用例
                </button>
            </fieldset>

            <p v-if="error" class="error" role="alert">{{ error }}</p>
            <button type="submit" :disabled="saving">{{ saving ? '保存中…' : '保存草稿' }}</button>
        </form>
    </section>
</template>