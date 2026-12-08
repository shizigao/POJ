import { createPinia } from "pinia";
import { createApp } from "vue";
import { setUnauthorizedHandler } from "./api/http";
import App from "./App.vue";
import { router } from "./router";
import { useAuthStore } from "./stores/auth";
import "./style.css";

const app = createApp(App);
const pinia = createPinia();

app.use(pinia);

const auth = useAuthStore(pinia);

setUnauthorizedHandler((requestToken) => {
  if (auth.token !== requestToken) return;

  auth.signOut();
  const current = router.currentRoute.value;
  if (current.meta.requiresAuth) {
    void router.replace({
      name: "login",
      query: { redirect: current.fullPath, reason: "expired" },
    });
  }
});

app.use(router);
app.mount("#app");
