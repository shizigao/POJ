import { createRouter, createWebHistory } from "vue-router";
import { useAuthStore } from "./stores/auth";
import LoginView from "./views/LoginView.vue";
import ProblemListView from "./views/ProblemListView.vue";
import ProblemDetailView from "./views/ProblemDetailView.vue";
import SubmissionDetailView from "./views/SubmissionDetailView.vue";
import SubmissionListView from "./views/SubmissionListView.vue";
import ForbiddenView from "./views/ForbiddenView.vue";
import AdminProblemListView from "./views/AdminProblemListView.vue";
import AdminProblemFormView from "./views/AdminProblemFormView.vue";
import AdminProblemDetailView from "./views/AdminProblemDetailView.vue";
import RegisterView from "./views/RegisterView.vue";
import RankingView from "./views/RankingView.vue";

export const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [
    { path: "/", redirect: { name: "problems" } },
    { path: "/login", name: "login", component: LoginView },
    { path: "/register", name: "register", component: RegisterView },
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
      path: "/submissions",
      name: "submissions",
      component: SubmissionListView,
      meta: { requiresAuth: true },
    },
    {
      path: "/submissions/:id",
      name: "submission-detail",
      component: SubmissionDetailView,
      meta: { requiresAuth: true },
    },
    {
      path: "/rankings",
      name: "rankings",
      component: RankingView,
      meta: { requiresAuth: true },
    },
    {
      path: "/forbidden",
      name: "forbidden",
      component: ForbiddenView,
      meta: { requiresAuth: true },
    },
    {
      path: "/admin/problems",
      name: "admin-problems",
      component: AdminProblemListView,
      meta: { requiresAuth: true, requiresAdmin: true },
    },
    {
      path: "/admin/problems/new",
      name: "admin-problem-new",
      component: AdminProblemFormView,
      props: { mode: "create" },
      meta: { requiresAuth: true, requiresAdmin: true },
    },
    {
      path: "/admin/problems/:id/edit",
      name: "admin-problem-edit",
      component: AdminProblemFormView,
      props: { mode: "edit" },
      meta: { requiresAuth: true, requiresAdmin: true },
    },
    {
      path: "/admin/problems/:id",
      name: "admin-problem-detail",
      component: AdminProblemDetailView,
      meta: { requiresAuth: true, requiresAdmin: true },
    },
    // 兜底路由表
    { path: "/:pathMatch(.*)*", redirect: { name: "problems" } },
  ],
});

router.beforeEach((to) => {
  const auth = useAuthStore();

  // 没有登录而且页面需要登录，就直接跳转到登录界面
  if (to.meta.requiresAuth && !auth.isAuthenticated) {
    return { name: "login", query: { redirect: to.fullPath } };
  }
  // 需要管理员权限且没有管理员权限，则跳转到forbidden页面
  if (to.meta.requiresAdmin && auth.user?.role !== "ADMIN") {
    return { name: "forbidden" };
  }
  // 已登录用户访问登录或注册入口时，返回题库。
  if (auth.isAuthenticated && (to.name === "login" || to.name === "register")) {
    return { name: "problems" };
  }
});
