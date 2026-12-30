/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

import { createRouter, createWebHistory } from 'vue-router'
import { auth, loginGuard } from './auth.js'
import { watch } from 'vue'
import LibraryView from './views/LibraryView.vue'
import DesktopOnlyView from './components/DesktopOnlyView.vue'
import { isPhoneLayout } from './mobile.js'
import { bindRouter } from './prefetch'
import { begin, done } from './route-progress'
import { scrollBehavior } from './route-scroll'

// 除首页外全部按需加载：AdminView / PlayView / GameEditView 都是上千行，
// 静态导入会把它们塞进首屏 bundle。路由路径增删要同步
// SpaFallbackController 的回退清单，否则直接访问会 404。
//
// DesktopOnlyView 是静态导入：它是路由守卫的兜底落点，按需加载会让
// 「点进维护页 → 被拦下」多一次 chunk 往返，在窄屏上能明显看到白屏。

/**
 * 维护类页面的标记。
 *
 * 这些页面是表格 + 拖拽排序 + 多列表单，窄屏下不是「挤一挤」而是真的没法用，
 * 所以移动端直接拦到 DesktopOnlyView，而不是硬塞一个半残布局。
 */
const desktopOnly = { desktopOnly: true }

const router = createRouter({
  history: createWebHistory(),
  scrollBehavior,
  routes: [
    { path: '/login', name: 'login', component: () => import('./views/LoginView.vue') },
    { path: '/', name: 'library', component: LibraryView },
    { path: '/games', name: 'games', component: () => import('./views/GameListView.vue') },
    { path: '/games/import', name: 'game-import', component: () => import('./views/GameImportView.vue'), meta: { desktopOnly: true, adminOnly: true } },
    { path: '/game/:id', name: 'game', component: () => import('./views/GameView.vue'), props: true },
    { path: '/game/:id/edit', name: 'game-edit', component: () => import('./views/GameEditView.vue'), props: true, meta: { desktopOnly: true, adminOnly: true } },
    { path: '/play/:id', name: 'play', component: () => import('./views/PlayView.vue'), props: true },
    { path: '/running', name: 'running', component: () => import('./views/RunningView.vue') },
    { path: '/settings', name: 'settings', component: () => import('./views/SettingsView.vue') },
    { path: '/admin', name: 'admin', component: () => import('./views/AdminView.vue'), meta: desktopOnly },
    { path: '/companies', name: 'companies', component: () => import('./views/CompanyManageView.vue'), meta: { desktopOnly: true, adminOnly: true } },
    { path: '/localization-groups', name: 'localization-groups', component: () => import('./views/LocalizationGroupManageView.vue'), meta: { desktopOnly: true, adminOnly: true } },
    { path: '/tags', name: 'tags', component: () => import('./views/TagManageView.vue'), meta: { desktopOnly: true, adminOnly: true } },
    // 守卫的落点必须是真实路由：用 push('/desktop-only') 才能在地址栏留下
    // 可分享、可刷新的 URL；直接渲染组件则刷新会 404
    { path: '/desktop-only', name: 'desktop-only', component: DesktopOnlyView },
  ],
})

// 预取模块不能导入 router.js（否则 router → 视图 → router 循环），
// 实例创建后注入给它，悬停预取才有 router.resolve 可用
bindRouter(router)

// 进度条只包住导航本身（chunk 下载），不接任何页面自己的 loading 状态。
// onError 也要收尾，否则导航失败时进度条会永远停在 90%。
/**
 * 是否手机形态：窄屏，或横屏手机（粗指针 + 矮视口）。
 *
 * 只看宽度会让 796px 的手机横屏绕过维护页守卫，直接打开 /admin、/tags、
 * /games/import——这些页面在手机上本来就没法用（MOBILE-PLAN §6.9）。
 */
function phoneLayout() {
  return isPhoneLayout.value
}

router.beforeEach((to) => {
  begin()
  const redirect = loginGuard(to)
  if (redirect !== true) return redirect
  // 登录模块启用后，后台管理只给管理员；普通用户即使知道地址也回首页。
  // 未启用登录时不限制（部署令牌是唯一的恢复通道）。
  if (auth.enforcing && auth.user?.role !== 'ADMIN'
      && (to.meta.adminOnly || to.name === 'admin' || to.path.startsWith('/admin'))) {
    return { path: '/', replace: true }
  }
  // 窄屏进维护页：拦到提示页。落点自身不带 desktopOnly，不会来回跳。
  // 必须 return 一个路由位置（而不是 false）：false 会取消导航，用户停在
  // 原页面，看起来像「点了没反应」。
  if (to.meta.desktopOnly && phoneLayout()) {
    // replace：把被拦的维护页从历史里换掉，否则提示页的「返回」会回到它、
    // 再被守卫拦回提示页，表现为点了没反应。
    return { name: 'desktop-only', replace: true }
  }
  return true
})
router.afterEach(() => { done() })
router.onError(() => { done() })

// 旋转/缩放跨过断点时不重新导航，守卫不会运行：停在维护页上转回竖屏，
// 页面会一直以桌面版渲染。这里补一次检查，命中就送去提示页。
watch(isPhoneLayout, (phone) => {
  const cur = router.currentRoute.value
  if (phone && cur.meta.desktopOnly) {
    router.replace({ name: 'desktop-only' })
  }
})

export default router
