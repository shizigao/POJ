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

// 主页面初始启动
async function bootstrap() {
  const message = document.getElementById("boot-message")!;
  const actions = document.getElementById("boot-actions")!;

  // 尝试恢复浏览器保存的数据
  if (!(await auth.restore())) {
    message.textContent = "暂时无法验证登录状态，请检查网络或稍后重试。";
    actions.hidden = false;
    document.getElementById("boot-retry")!.onclick = () => window.location.reload();
    document.getElementById("boot-forget")!.onclick = () => {
      auth.signOut();
      mountApp();
    };
    return;
  }
  mountApp();
}

function mountApp() {
  // 安装 Router 时才开始首次导航，此时身份已经确定。
  app.use(router);
  app.mount("#app");
}

void bootstrap();