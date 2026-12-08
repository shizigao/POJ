<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { ApiError, requestJson } from '../api/http'
import type { ProblemDetail, SubmissionCreated } from '../api/types'
import { useAuthStore } from '../stores/auth'

const STARTER_CODE = `public class Main {
    public static void main(String[] args) {
    }
}
`
const MAX_SOURCE_LENGTH = 20_000

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const problem = ref<ProblemDetail | null>(null)
const sourceCode = ref(STARTER_CODE)
const loading = ref(false)
const loadError = ref('')
const retryCount = ref(0)
const submitting = ref(false)
const submitError = ref('')
let submitController: AbortController | undefined

const problemId = computed(() =>
    typeof route.params.id === 'string' ? route.params.id : '',
)
const listQuery = computed(() => ({ page: route.query.page }))

watch(
    [problemId, retryCount],
    async ([id], _oldValues, onCleanup) => {
        const token = auth.token
        if (!token) return

        const controller = new AbortController()
        onCleanup(() => {
            controller.abort()
            submitController?.abort()
        })

        problem.value = null
        sourceCode.value = STARTER_CODE
        loading.value = true
        loadError.value = ''
        submitting.value = false
        submitError.value = ''

        try {
            const data = await requestJson<ProblemDetail>(
                `/api/problems/${encodeURIComponent(id)}`,
                { token, signal: controller.signal },
            )
            if (!controller.signal.aborted) problem.value = data
        } catch (err) {
            if (controller.signal.aborted) return

            loadError.value =
                err instanceof ApiError && (err.status === 404 || err.status === 400)
                    ? '题目不存在或暂时不可见。'
                    : '题目加载失败，请重试。'
        } finally {
            if (!controller.signal.aborted) loading.value = false
        }
    },
    { immediate: true },
)

async function submit() {
    const token = auth.token
    const id = problem.value?.id
    const routeId = problemId.value
    if (!id || !token || submitting.value) return

    submitError.value = ''
    if (!sourceCode.value.trim() || sourceCode.value.length > MAX_SOURCE_LENGTH) {
        submitError.value = '请输入 Java 代码，长度不能超过 20,000。'
        return
    }

    const controller = new AbortController()
    submitController = controller
    submitting.value = true

    try {
        const created = await requestJson<SubmissionCreated>(
            `/api/problems/${encodeURIComponent(id)}/submissions`,
            {
                method: 'POST',
                token,
                signal: controller.signal,
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ language: 'JAVA', sourceCode: sourceCode.value }),
            },
        )
        if (controller.signal.aborted || problemId.value !== routeId || auth.token !== token) return

        await router.push({
            name: 'submission-detail',
            params: { id: created.id },
            query: listQuery.value,
        })
    } catch (err) {
        if (controller.signal.aborted || auth.token !== token) return

        if (err instanceof ApiError && err.status === 400) {
            submitError.value = '提交内容不符合要求，请检查代码。'
        } else if (err instanceof ApiError && err.status === 404) {
            submitError.value = '当前题目已不可提交。'
        } else {
            submitError.value = '未收到成功确认。请先核对是否已生成提交，再决定是否重试。'
        }
    } finally {
        if (submitController === controller) {
            submitController = undefined
            submitting.value = false
        }
    }
}
</script>

<template>
    <div class="workbench">
        <RouterLink :to="{ name: 'problems', query: listQuery }">返回题库</RouterLink>
        <p v-if="loading" role="status">正在加载题目…</p>
        <div v-else-if="loadError" class="panel">
            <p class="error" role="alert">{{ loadError }}</p>
            <button type="button" class="secondary" @click="retryCount++">重试</button>
        </div>

        <div v-else-if="problem" class="workbench-grid">
            <article class="panel">
                <h1>{{ problem.title }}</h1>
                <p class="task-meta">
                    题号 {{ problem.id }} · {{ problem.timeLimitMs }} ms · {{ problem.memoryLimitMb }} MB
                </p>

                <h2>题目描述</h2>
                <p class="task-text">{{ problem.statement }}</p>
                <h2>输入</h2>
                <p class="task-text">{{ problem.inputDescription }}</p>
                <h2>输出</h2>
                <p class="task-text">{{ problem.outputDescription }}</p>

                <section v-for="(example, index) in problem.examples" :key="index">
                    <h2>样例 {{ index + 1 }}</h2>
                    <h3>输入</h3>
                    <pre class="code-block">{{ example.input }}</pre>
                    <h3>输出</h3>
                    <pre class="code-block">{{ example.output }}</pre>
                </section>
            </article>

            <section class="panel" aria-labelledby="submit-title">
                <h2 id="submit-title">提交 Java 代码</h2>
                <form class="code-form" @submit.prevent="submit">
                    <label for="source-code">源代码</label>
                    <textarea id="source-code" v-model="sourceCode" class="source-editor" :maxlength="MAX_SOURCE_LENGTH"
                        :disabled="submitting" rows="18" spellcheck="false" autocapitalize="off" required></textarea>
                    <p v-if="submitError" class="error" role="alert">{{ submitError }}</p>
                    <button type="submit" :disabled="submitting">
                        {{ submitting ? '提交中…' : '提交代码' }}
                    </button>
                </form>
            </section>
        </div>
    </div>
</template>