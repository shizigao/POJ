import { createRouter, createWebHistory } from "vue-router";
import { useAuthStore } from "./stores/auth";
import LoginView from "./views/LoginView.vue";
import ProblemListView from "./views/ProblemListView.vue";
import ProblemDetailView from "./views/ProblemDetailView.vue";
import SubmissionDetailView from "./views/SubmissionDetailView.vue";

export const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [
    { path: "/", redirect: { name: "problems" } },
    { path: "/login", name: "login", component: LoginView },
    {
      path: "/problems",
      name: "problems",
      component: ProblemListView,
      meta: { requiresAuth: true },
    },
    {
      path: "/problems/:id",
      name: "problem-detail",
      component: ProblemDetailView,
      meta: { requiresAuth: true },
    },
    {
      path: "/submissions/:id",
      name: "submission-detail",
      component: SubmissionDetailView,
      meta: { requiresAuth: true },
    },
    { path: "/:pathMatch(.*)*", redirect: { name: "problems" } },
  ],
});

router.beforeEach((to) => {
  const auth = useAuthStore();

  if (to.meta.requiresAuth && !auth.isAuthenticated) {
    return { name: "login", query: { redirect: to.fullPath } };
  }

  if (to.name === "login" && auth.isAuthenticated) {
    return { name: "problems" };
  }
});
