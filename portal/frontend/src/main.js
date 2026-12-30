/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
// 只引 Element Plus 实际用到的组件样式（全站在 feedback.js 里只用
// ElMessage / ElMessageBox）。全量 index.css 有 434 KB，其中 361 KB 用不上。
// MessageBox 自带按钮与关闭图标，所以 el-button / el-icon 也要带上。
import 'element-plus/theme-chalk/base.css'
import 'element-plus/theme-chalk/el-message.css'
import 'element-plus/theme-chalk/el-message-box.css'
import 'element-plus/theme-chalk/el-button.css'
import 'element-plus/theme-chalk/el-icon.css'
import 'element-plus/theme-chalk/el-overlay.css'
import 'element-plus/theme-chalk/dark/css-vars.css'
import './styles.css'
import { BUILTIN_THEMES } from './theme.js'
import { initTheme } from './theme-store.js'
import { setStorageAccount } from './legacy-storage.js'
import { loadSettings } from './feature-flags.js'
import { auth, initAuth } from './auth.js'
import { loadI18n, loadLoginI18n } from './i18n.js'

// 账号确认前不读取任何个人偏好。登录和退出均整页跳转。
initAuth().then(async () => {
  setStorageAccount(auth.user?.id)
  const theme = new URLSearchParams(location.search).get('theme')
  const forced = BUILTIN_THEMES.some((t) => t.id === theme) ? theme : null
  const loginPage = auth.enforcing && !auth.user
  const settings = auth.user ? loadSettings() : Promise.resolve({})
  await Promise.all([
    settings.then(s => initTheme(s.defaultTheme, forced)),
    loginPage ? loadLoginI18n() : loadI18n(),
  ])
}).finally(() => {
  createApp(App).use(router).mount('#app')
})
