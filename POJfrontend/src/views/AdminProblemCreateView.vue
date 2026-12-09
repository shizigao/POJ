<script setup lang="ts">
import { onUnmounted, reactive, ref } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { ApiError, requestJson } from '../api/http'
import type { CreateProblemRequest, CreateProblemTestCase, ProblemCreated } from '../api/types'
import { useAuthStore } from '../stores/auth'

type CaseField = CreateProblemTestCase & { key: number }

const auth = useAuthStore()
const router = useRouter()

let nextCaseKey = 0
let activeRequest: AbortController | undefined

function newCase(sample: boolean): CaseField {
    return { key: ++nextCaseKey, sample, input: '', expectedOutput: '' }
}

const draft = reactive({
    title: '',
    statement: '',
    inputDescription: '',
    outputDescription: '',
    timeLimitMs: 1000 as number | '',
    memoryLimitMb: 128 as number | '',
    testCases: [newCase(true), newCase(false)],
})

const saving = ref(false)
const error = ref('')

onUnmounted(() => activeRequest?.abort())

function inRange(value: number | '', min: number, max: number): value is number {
    return typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max
}

async function saveDraft() {
    const token = auth.token
    if (!token || saving.value) return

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

    const controller = new AbortController()
    activeRequest = controller
    saving.value = true

    try {
        const created = await requestJson<ProblemCreated>('/api/admin/problems', {
            method: 'POST',
            token,
            signal: controller.signal,
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload),
        })
        if (controller.signal.aborted || auth.token !== token) return

        await router.replace({
            name: 'admin-problem-detail',
            params: { id: created.id },
            query: { status: 'DRAFT' },
        })
    } catch (err) {
        if (controller.signal.aborted || auth.token !== token) return

        if (err instanceof ApiError && err.status === 400) {
            error.value = '题目内容不符合要求，请检查限制和测试用例。'
        } else if (err instanceof ApiError && err.status === 403) {
            error.value = '当前登录凭据没有创建题目的权限。'
        } else {
            error.value = '未收到保存成功的确认。请先到草稿列表核对，再决定是否重试。'
        }
    } finally {
        activeRequest = undefined
        saving.value = false
    }
}
</script>

<template>
    <section class="workbench" aria-labelledby="problem-create-title">
        <RouterLink :to="{ name: 'admin-problems' }">返回题目管理</RouterLink>

        <form class="panel admin-form" @submit.prevent="saveDraft">
            <h1 id="problem-create-title">新建题目</h1>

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