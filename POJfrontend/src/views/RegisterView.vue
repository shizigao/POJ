<script setup lang="ts">
import { onUnmounted, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { ApiError, requestJson } from '../api/http'
import type { UserProfile } from '../api/types'

const route = useRoute()
const router = useRouter()

const username = ref('')
const password = ref('')
const passwordAgain = ref('')
const submitting = ref(false)
const error = ref('')

let activeRequest: AbortController | undefined

onUnmounted(() => activeRequest?.abort())

async function submit() {
    if (submitting.value) return

    error.value = ''
    const name = username.value.trim()
    const secret = password.value

    // 展开字符串按 Unicode 码点计数，与后端用户名长度规则对应。
    if (!name || [...name].length > 50) {
        error.value = '请输入 1 到 50 个字符的用户名。'
        return
    }
    // 字符串长度和 UTF-8 字节数分别对应后端的两个密码长度检查。
    if (!secret.trim() || secret.length < 4 || new TextEncoder().encode(secret).length > 72) {
        error.value = '密码至少 4 个字符，最多 72 个 UTF-8 字节，且不能全为空格。'
        return
    }
    if (secret !== passwordAgain.value) {
        error.value = '两次输入的密码不一致。'
        return
    }

    const controller = new AbortController()
    activeRequest = controller
    submitting.value = true

    try {
        await requestJson<UserProfile>('/api/auth/register', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ username: name, password: secret }),
            signal: controller.signal,
        })
    } catch (err) {
        if (controller.signal.aborted) return

        if (err instanceof ApiError && err.status === 409) {
            error.value = '这个用户名已被使用，请换一个。'
        } else if (err instanceof ApiError && err.status === 400) {
            error.value = '请检查用户名和密码格式。'
        } else {
            error.value = '暂时无法确认注册结果，请稍后先尝试用该用户名登录。'
        }
        return
    } finally {
        activeRequest = undefined
        submitting.value = false
    }

    if (controller.signal.aborted) return

    password.value = ''
    passwordAgain.value = ''
    await router.replace({
        name: 'login',
        query: { registered: '1', redirect: route.query.redirect },
    })
}
</script>

<template>
    <section class="login-panel panel" aria-labelledby="register-title">
        <h1 id="register-title">注册 POJ</h1>

        <form class="login-form" @submit.prevent="submit">
            <label for="register-username">用户名</label>
            <input id="register-username" v-model="username" autocomplete="username" :disabled="submitting" required />

            <label for="register-password">密码</label>
            <input id="register-password" v-model="password" type="password" autocomplete="new-password"
                aria-describedby="register-password-hint" :disabled="submitting" required />
            <small id="register-password-hint">至少 4 个字符，最多 72 个 UTF-8 字节。</small>

            <label for="register-confirm-password">确认密码</label>
            <input id="register-confirm-password" v-model="passwordAgain" type="password" autocomplete="new-password"
                :disabled="submitting" required />

            <p v-if="error" class="error" role="alert">{{ error }}</p>
            <button type="submit" :disabled="submitting">
                {{ submitting ? '注册中…' : '注册' }}
            </button>
        </form>

        <p>
            已有账号？
            <RouterLink :to="{ name: 'login', query: { redirect: route.query.redirect } }">
                返回登录
            </RouterLink>
        </p>
    </section>
</template>