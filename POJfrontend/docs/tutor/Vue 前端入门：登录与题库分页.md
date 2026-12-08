# POJ 前端入门：应用导航、登录与题目分页

这一章的目标是在浏览器里跑通 **打开题库 → 登录 → 回到原来的题库页 → 翻页 → 退出登录**。等这条链路跑通，再沿用同一套请求和路由基础做题目详情、编辑代码和判题结果。

你已经有 Vue 3、TypeScript 和 Vite 工程。本章在 `POJfrontend` 中增加 Pinia 和 Vue Router，直接使用现有后端，无需为这一章增加后端接口。示例里的文件路径都相对于 `POJfrontend`。

## 1. 先理解各部分为什么存在

| 部分 | 负责什么 |
| --- | --- |
| Vue 页面 | 显示表单、题目、加载状态和错误，响应用户操作 |
| Vue Router | 根据 URL 决定显示哪个页面，登录前记住用户原本要访问的地址 |
| Pinia | 保存多个页面都要用的登录令牌和用户资料 |
| `fetch` 封装 | 发送 HTTP 请求，按需附加 Bearer Token，并将失败响应转成可处理的错误 |
| Vite 开发代理 | 在开发时把浏览器发往 `/api` 的请求转给 Spring Boot |
| Spring Boot | 校验账号和 JWT，读取数据库并返回题目数据 |

一次登录和翻页，大致会经过这些步骤：

```text
打开 /problems?page=2
  → 路由守卫发现未登录，跳转到登录页并保留目的地址
  → 登录表单调用 Pinia，Pinia 先拿 JWT，再读取用户资料
  → 登录页跳回 /problems?page=2
  → 题库页根据 URL 请求第 2 页
  → 请求携带 Bearer Token，经 Vite 转给 Spring Boot
```

页码放在 URL，是因为它应该跟着浏览器的前进和后退改变。题目数据、加载状态和表单内容只在自己的页面使用，先放在组件里。Pinia 仅管理登录状态。本章选择把 JWT 保存在内存里，因此整页刷新后需要重新登录，刷新前的目标地址仍能由路由守卫保留。 [Pinia Store](https://pinia.vuejs.org/core-concepts/)

本章使用下面三个后端接口。准备一个之前注册好的账号即可，注册页面可以复用后端已有的注册接口，在后续补上。

| 接口 | 请求 | 返回要用到的字段 |
| --- | --- | --- |
| `POST /api/auth/login` | JSON，包含 `username` 和 `password` | `accessToken`、`expiresIn` |
| `GET /api/auth/me` | Bearer Token | `id`、`username`、`nickname`、`role` |
| `GET /api/problems?page=1&size=20` | Bearer Token | `page`、`size`、`total`、`records`，每条题目摘要有 `id` 和 `title` |

## 2. 安装依赖，接通开发代理

在 PowerShell 进入前端目录，安装 Pinia 和 Vue Router。

```powershell
Set-Location E:\Projects\POJ\POJfrontend
npm install pinia vue-router
```

使用工程原来的 npm 脚本。上面的安装会更新 `package.json` 和 `package-lock.json`。前端仍由 Vite 启动，后端仍启动普通 Web API，端口为 8080。

替换 `vite.config.ts`。组件里的请求只写 `/api/...`，浏览器会把它当成访问当前前端站点。Vite 开发服务器识别这个路径前缀，再转发给 Spring Boot。`/api` 是后端路由本来就有的部分，所以不需要重写路径。以后部署时，可以在部署服务器上配置相同的 `/api` 转发。 [Vite 代理选项](https://vite.dev/config/server-options.html#server-proxy)

```ts
import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

export default defineConfig({
  plugins: [vue()],
  server: {
    proxy: {
      '/api': 'http://127.0.0.1:8080',
    },
  },
})
```

本章会用到这些文件。

```text
src/
  api/
    http.ts
    types.ts
  stores/
    auth.ts
  views/
    LoginView.vue
    ProblemListView.vue
  router.ts
  App.vue
  main.ts
  style.css
```

## 3. 定义数据类型和请求函数

### 新建 `src/api/types.ts`

TypeScript 类型描述收到的数据形状。后端把题目 ID 和用户 ID 都返回为字符串，前端继续用字符串，避免将数据库大整数转成 JavaScript 数字后丢失精度。 `Page<T>` 表示这是一页任意类型的数据，题库页用 `Page<ProblemSummary>`。

```ts
export interface LoginResponse {
  accessToken: string
  expiresIn: number
}

export interface UserProfile {
  id: string
  username: string
  nickname: string | null
  role: string
}

export interface ProblemSummary {
  id: string
  title: string
}

export interface Page<T> {
  page: number
  size: number
  total: number
  records: T[]
}
```

### 新建 `src/api/http.ts`

浏览器的 `fetch` 遇到 HTTP `401` 或 `500` 时通常仍返回一个 `Response`。这里检查 `response.ok`，把失败转成包含状态码的 `ApiError`。这个函数只读取返回 JSON 的接口，三个当前接口都符合。调用端用类型参数描述成功结果，类型参数本身不会验证服务器实际返回的 JSON。 [Fetch API](https://developer.mozilla.org/en-US/docs/Web/API/Fetch_API/Using_Fetch#checking_response_status)

```ts
export class ApiError extends Error {
  readonly status: number

  constructor(status: number) {
    super(`HTTP ${status}`)
    this.name = 'ApiError'
    this.status = status
  }
}

type ApiOptions = RequestInit & { token?: string }

let unauthorizedHandler: ((requestToken: string) => void) | undefined

export function setUnauthorizedHandler(handler: (requestToken: string) => void) {
  unauthorizedHandler = handler
}

export async function requestJson<T>(path: string, options: ApiOptions = {}): Promise<T> {
  const { token, ...init } = options
  const headers = new Headers(init.headers)
  headers.set('Accept', 'application/json')

  if (token) {
    headers.set('Authorization', `Bearer ${token}`)
  }

  const response = await fetch(path, { ...init, headers })

  if (!response.ok) {
    if (response.status === 401 && token) {
      unauthorizedHandler?.(token)
    }
    throw new ApiError(response.status)
  }

  return (await response.json()) as T
}
```

只有带令牌的请求遇到 `401` 才会通知全局处理器。登录请求没有令牌，账号密码错误时由登录表单自己展示错误。请求层把旧令牌也传给回调，应用入口就可以识别已过时的失败响应，避免旧请求把后来成功登录的会话清掉。

## 4. 用 Pinia 存放登录状态

### 新建 `src/stores/auth.ts`

登录分两次请求。先拿 JWT，再用它查 `/me`，资料也读取成功以后才把两者一起写进 Pinia。退出登录只清掉这两个状态。

```ts
import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { requestJson } from '../api/http'
import type { LoginResponse, UserProfile } from '../api/types'

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string | null>(null)
  const user = ref<UserProfile | null>(null)
  const isAuthenticated = computed(() => token.value !== null && user.value !== null)

  async function signIn(username: string, password: string) {
    const login = await requestJson<LoginResponse>('/api/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password }),
    })

    const profile = await requestJson<UserProfile>('/api/auth/me', {
      token: login.accessToken,
    })

    token.value = login.accessToken
    user.value = profile
  }

  function signOut() {
    token.value = null
    user.value = null
  }

  return { token, user, isAuthenticated, signIn, signOut }
})
```

`ref` 表示值变后 Vue 可以跟着更新界面，`computed` 表示从现有状态计算出的值。在 Store 函数内部读写 `token.value`，在组件里通过 `auth.token` 读取，Pinia 已经替你解包。密码只存在于表单和本次请求中，请求失败或退出时也不需要保存密码。

## 5. 接好路由和应用导航

### 新建 `src/router.ts`

为需要登录的页面加上 `meta.requiresAuth`。路由守卫在页面显示前读取 Pinia，未登录就跳到登录页。 `to.fullPath` 包含路径和查询参数，所以它可以保留 `/problems?page=2`。前端守卫负责导航体验，后端仍会逐次校验 JWT。 [Vue Router 导航守卫](https://router.vuejs.org/guide/advanced/navigation-guards.html) · [路由元信息](https://router.vuejs.org/guide/advanced/meta.html)

```ts
import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from './stores/auth'
import LoginView from './views/LoginView.vue'
import ProblemListView from './views/ProblemListView.vue'

export const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [
    { path: '/', redirect: { name: 'problems' } },
    { path: '/login', name: 'login', component: LoginView },
    {
      path: '/problems',
      name: 'problems',
      component: ProblemListView,
      meta: { requiresAuth: true },
    },
    { path: '/:pathMatch(.*)*', redirect: { name: 'problems' } },
  ],
})

router.beforeEach((to) => {
  const auth = useAuthStore()

  if (to.meta.requiresAuth && !auth.isAuthenticated) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }

  if (to.name === 'login' && auth.isAuthenticated) {
    return { name: 'problems' }
  }
})
```

### 替换 `src/main.ts`

先安装 Pinia，再安装 Router，路由守卫第一次运行时才有 Store 可以取。应用入口也负责把请求层的 `401` 通知接到登录状态和路由上。这样请求层本身不需要导入 Router 或 Store。 [在组件外使用 Pinia](https://pinia.vuejs.org/core-concepts/outside-component-usage.html)

```ts
import { createPinia } from 'pinia'
import { createApp } from 'vue'
import { setUnauthorizedHandler } from './api/http'
import App from './App.vue'
import { router } from './router'
import { useAuthStore } from './stores/auth'
import './style.css'

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)

const auth = useAuthStore(pinia)

setUnauthorizedHandler((requestToken) => {
  if (auth.token !== requestToken) return

  auth.signOut()
  const current = router.currentRoute.value
  if (current.meta.requiresAuth) {
    void router.replace({
      name: 'login',
      query: { redirect: current.fullPath, reason: 'expired' },
    })
  }
})

app.use(router)
app.mount('#app')
```

`router.push()` 会增加一条浏览历史，适合翻页。 `router.replace()` 替换当前历史项，适合登录成功或退出时跳转，浏览器后退时无需再经过这次临时跳转。

### 替换 `src/App.vue`

`App.vue` 是常驻的应用外壳。导航放这里，`RouterView` 下面的内容则跟着 URL 换成登录页或题库。

```vue
<script setup lang="ts">
import { RouterLink, RouterView, useRouter } from 'vue-router'
import { useAuthStore } from './stores/auth'

const auth = useAuthStore()
const router = useRouter()

function logout() {
  auth.signOut()
  void router.replace({ name: 'login' })
}
</script>

<template>
  <header class="site-header">
    <nav class="header-inner" aria-label="主导航">
      <RouterLink class="brand" :to="{ name: 'problems' }">POJ</RouterLink>

      <template v-if="auth.user">
        <RouterLink :to="{ name: 'problems' }">题库</RouterLink>
        <div class="account">
          <span>{{ auth.user.nickname || auth.user.username }}</span>
          <button type="button" class="secondary" @click="logout">退出登录</button>
        </div>
      </template>
    </nav>
  </header>

  <main class="page-shell">
    <RouterView />
  </main>
</template>
```

目前全局导航只放已有页面。也可以在 `index.html` 把 `lang` 改成 `zh-CN`，把 `title` 改成 `POJ 题库`。若仍使用模板的图标，可以删掉指向模板 favicon 的 `link`。

## 6. 实现登录页

### 新建 `src/views/LoginView.vue`

表单的用户名、密码和提交中的状态都是登录页自己的数据。用 `v-model` 将输入框和变量绑定，用 `@submit.prevent` 拦截浏览器默认的表单跳转。提交期间禁用按钮，避免重复请求。

登录成功后，只有 `redirect` 解析为当前应用里受保护的页面，才会跳转过去。其他情况回到题库首页。

```vue
<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from '../api/http'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const username = ref('')
const password = ref('')
const submitting = ref(false)
const error = ref('')

async function submit() {
  if (submitting.value) return

  error.value = ''
  submitting.value = true

  try {
    try {
      await auth.signIn(username.value.trim(), password.value)
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        error.value = '用户名或密码错误，请重试。'
      } else if (err instanceof ApiError && err.status === 400) {
        error.value = '请检查用户名和密码格式。'
      } else {
        error.value = '暂时无法登录，请确认后端已启动后重试。'
      }
      return
    }

    const redirect = route.query.redirect
    const canReturn =
      typeof redirect === 'string' &&
      redirect.startsWith('/') &&
      !redirect.startsWith('//') &&
      !redirect.includes('\\') &&
      router.resolve(redirect).meta.requiresAuth === true

    await router.replace(canReturn ? redirect : { name: 'problems' })
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <section class="login-panel panel" aria-labelledby="login-title">
    <h1 id="login-title">登录 POJ</h1>
    <p v-if="route.query.reason === 'expired'" class="notice" role="status">
      登录已失效，请重新登录。
    </p>

    <form class="login-form" @submit.prevent="submit">
      <label for="username">用户名</label>
      <input id="username" v-model="username" autocomplete="username" required />

      <label for="password">密码</label>
      <input
        id="password"
        v-model="password"
        type="password"
        autocomplete="current-password"
        required
      />

      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <button type="submit" :disabled="submitting">
        {{ submitting ? '登录中…' : '登录' }}
      </button>
    </form>
  </section>
</template>
```

这里 `try/finally` 保证提交结束后恢复按钮。内部的 `catch` 只解释登录请求失败，路由跳转放在登录成功之后。密码按原样传给后端，用户名才去掉首尾空白。

## 7. 实现分页题库

### 新建 `src/views/ProblemListView.vue`

题库用 URL 作为页码来源。点击翻页只改地址，`watch` 看到页码变化就重新拉数据。刷新、手动改 URL、按浏览器后退都走同一条逻辑。题目列表采用后端给定的顺序和总数。

翻得很快时，上一页的 HTTP 响应可能最后才到。 `AbortController` 在开始新查询或离开页面时取消旧请求，避免过时数据覆盖当前页。 [Vue 侦听器与清理](https://vuejs.org/guide/essentials/watchers.html#side-effect-cleanup)

```vue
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
                <td>{{ problem.title }}</td>
              </tr>
            </tbody>
          </table>
          <nav class="pagination" aria-label="题库分页">
            <button
              type="button"
              class="secondary"
              :disabled="page <= 1"
              @click="changePage(page - 1)"
            >
              上一页
            </button>
            <span>第 {{ page }} / {{ pageCount }} 页 · 共 {{ result.total }} 题</span>
            <button
              type="button"
              class="secondary"
              :disabled="page >= pageCount"
              @click="changePage(page + 1)"
            >
              下一页
            </button>
          </nav>
        </template>
      </template>
    </div>
  </section>
</template>
```

`watch` 的 `immediate: true` 让第一次进入也拉数据。重试通过改变 `retryCount` 触发同一个请求逻辑。非法页码按第 1 页读取；合法页码超出末页时，相应页面会展示返回第一页的按钮。题目详情接好后，再把表格里的标题改成 `RouterLink`。

## 8. 加一份够用的基础样式

### 替换 `src/style.css`

原来的 Vite 演示样式会影响页面对齐。这里的 CSS 负责顶部导航、表单、题库表格和窄屏适配。先用系统字体和原生表单控件，后续增加题目详情时也能沿用。

```css
:root {
  font-family: system-ui, "Microsoft YaHei", sans-serif;
  color: #162522;
  background: #f4f7f5;
  line-height: 1.55;
  font-synthesis: none;
}

* { box-sizing: border-box; }

body { margin: 0; }

a { color: #195c49; }

button, input { font: inherit; }

button {
  border: 1px solid #195c49;
  border-radius: 8px;
  padding: 0.55rem 0.9rem;
  background: #195c49;
  color: white;
  cursor: pointer;
}

button.secondary {
  background: white;
  color: #195c49;
}

button:disabled {
  opacity: 0.55;
  cursor: default;
}

:focus-visible {
  outline: 3px solid #4f8f7c;
  outline-offset: 3px;
}

.site-header {
  border-bottom: 1px solid #dce5df;
  background: white;
}

.header-inner, .page-shell {
  width: min(100% - 2rem, 62rem);
  margin-inline: auto;
}

.header-inner, .account, .pagination {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.75rem;
}

.header-inner { min-height: 4rem; }

.header-inner a { text-decoration: none; }

.brand {
  font-size: 1.2rem;
  font-weight: 750;
}

.account { margin-inline-start: auto; }

.page-shell { padding-block: 2rem; }

h1 {
  margin: 0 0 1rem;
  font-size: 1.6rem;
}

.panel {
  padding: clamp(1rem, 3vw, 1.75rem);
  border: 1px solid #dce5df;
  border-radius: 12px;
  background: white;
}

.login-panel {
  max-width: 27rem;
  margin-inline: auto;
}

.login-form {
  display: grid;
  gap: 0.65rem;
}

.login-form input {
  min-width: 0;
  padding: 0.6rem 0.7rem;
  border: 1px solid #9cac9f;
  border-radius: 8px;
  color: inherit;
}

.login-form button { margin-top: 0.4rem; }

.error { color: #9b2929; }

.notice { color: #375650; }

.problem-table {
  width: 100%;
  border-collapse: collapse;
  text-align: left;
}

.problem-table th, .problem-table td {
  padding: 0.7rem 0.5rem;
  border-bottom: 1px solid #e3ebe6;
}

.problem-table th:first-child { width: 7rem; }

.problem-table td:last-child { overflow-wrap: anywhere; }

.pagination {
  justify-content: flex-end;
  margin-top: 1rem;
}
```

## 9. 怎么一步步验收

在两个终端分别启动后端和前端。后端使用普通 Web API 启动方式，题目列表这一章无需启动判题 Worker。前端实际端口以 Vite 输出为准。以下命令分别在对应的目录执行。

```powershell
# 后端终端
Set-Location E:\Projects\POJ\POJbackend
mvn spring-boot:run
```

```powershell
# 前端终端
Set-Location E:\Projects\POJ\POJfrontend
npm run dev
```

1. **检查路由。** 打开前端的 `/problems?page=2`。未登录时应该跳到登录页，地址中应有编码后的 `redirect`，解码后是原题库地址。
2. **检查错误密码。** 用错误密码登录，页面应留在登录表单并显示错误。正确登录后，在浏览器 Network 面板应依次看到 `POST /api/auth/login`、`GET /api/auth/me` 和 `GET /api/problems?page=2&size=20`。后两次请求应带 Bearer Token。
3. **检查分页。** 用已有题目验证首页。如果已发布题目不足 21 道，可以暂时把 `PAGE_SIZE` 改成 2，准备至少 3 道已发布题目。点击下一页，再使用浏览器后退，确认页码和题目一起恢复。完成后可把每页条数改回 20。
4. **检查空数据与重试。** 手动进入一个超出总页数的页码，应看到“返回第一页”。如果后端暂时不可用，题库应显示加载失败，恢复后点击“重试”可以重新获取数据。
5. **检查退出和刷新。** 点击退出后再次访问题库，应跳回登录页。在题库页整页刷新也会回到登录页，这是本章所选的内存登录方式。若收到带当前令牌的 API `401`，页面会提示重新登录。
6. **跑构建检查。** 在前端目录执行 `npm run build`，让项目现有的 `vue-tsc` 检查类型，再由 Vite 打包。

遇到问题时优先看请求卡在哪一段。

| 现象 | 先排查 |
| --- | --- |
| `/api` 返回前端的 HTML，或者报 JSON 解析错误 | 检查 Vite 代理是否写对，修改配置后重启 Vite |
| 代理报连接拒绝 | 检查普通 Spring Boot 进程是否监听 8080 |
| 登录成功但题库返回 `401` | 看 `/me` 和题库请求是否都有 `Authorization`，令牌是否有效 |
| 页码改变但列表不变 | 对照地址栏、Network 请求里的 `page`，以及后端响应中的 `records` |
| 开发环境可用，部署后直接访问 `/problems` 返回 `404` | 配置服务器把前端页面路径回退到 `index.html`，保留对 `/api` 的后端转发 |

最后一项对应 Router 的 `createWebHistory()`。它让 URL 保持正常的路径形式，部署时需要服务器协助处理直接访问或刷新页面。 [Vue Router History 模式](https://router.vuejs.org/guide/essentials/history-mode.html)

这一章完成后，下一章可以从题目列表增加 `/problems/:id` 入口。在详情页展示题面并提交 Java，成功后跳到提交详情。到那时只需给新路由标记需要登录，继续复用登录 Store 和请求函数。
