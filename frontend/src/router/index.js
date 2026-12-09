import { createRouter, createWebHashHistory } from "vue-router"

const Configuration = () => import("@/features/configuration/Configuration.vue")
const BugList = () => import("@/features/bugs/BugList.vue")
const BugView = () => import("@/features/bugs/BugView.vue")
const RunList = () => import("@/features/runs/RunList.vue")
const RunView = () => import("@/features/runs/RunView.vue")

const routes = [
  { path: '/', component: Configuration },
  { path: '/configuration', component: Configuration },
  { path: '/runs', component: RunList },
  { path: '/bugs', component: BugList },
  { path: '/bug_view/:bug_id', component: BugView, props: true },
  { path: '/run_view/:run_id', component: RunView, props: true }
]

const router = createRouter({
  history: createWebHashHistory(),
  routes,
})

export default router
