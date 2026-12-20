import { defineStore } from "pinia";
import { computed, ref } from "vue";
import { ApiError, request, requestJson } from "../api/http";
import type { LoginResponse, UserProfile } from "../api/types";

export const useAuthStore = defineStore("auth", () => {
  const token = ref<string | null>(null);
  const user = ref<UserProfile | null>(null);
  const isAuthenticated = computed(
    () => token.value !== null && user.value !== null,
  );

  async function signIn(username: string, password: string) {
    const login = await requestJson<LoginResponse>("/api/auth/login", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username, password }),
    });

    const profile = await requestJson<UserProfile>("/api/auth/me", {
      token: login.accessToken,
    });

    token.value = login.accessToken;
    user.value = profile;
  }

  function signOut() {
    token.value = null;
    user.value = null;
  }

  // 主动退出才发网络请求。main.ts 中处理 401 的代码仍调用 signOut()。
  async function logout(all = false): Promise<boolean> {
    const current = token.value;
    if (!current) return true;

    const controller = new AbortController();
    const timer = window.setTimeout(() => controller.abort(), 5000);
    try {
      await request(all ? "/api/auth/logout-all" : "/api/auth/logout", {
        method: "POST",
        token: current,
        signal: controller.signal,
      });
      return true;
    } catch (err) {
      // 401 只说明这份令牌已经不可用，不能确认其他设备是否已退出。
      return !all && err instanceof ApiError && err.status === 401;
    } finally {
      window.clearTimeout(timer);
      // 请求返回前如果状态已切换到另一个登录，不能清掉新令牌。
      if (token.value === current) signOut();
    }
  }

  return { token, user, isAuthenticated, signIn, signOut, logout };
});
