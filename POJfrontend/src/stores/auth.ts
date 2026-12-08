import { defineStore } from "pinia";
import { computed, ref } from "vue";
import { requestJson } from "../api/http";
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

  return { token, user, isAuthenticated, signIn, signOut };
});
