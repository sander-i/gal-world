/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

import { computed, ref } from 'vue'
import {
  BUILTIN_THEMES, DEFAULT_THEME_ID, THEME_STORAGE_KEY, applyTheme, parseStoredTheme, resolveTheme,
} from './theme.js'
import { migrateStorage, storageKey } from './legacy-storage.js'

const CUSTOM_KEY = 'moeshelf.themes.custom'

/**
 * 站点默认主题（SpaFallbackController 下发的 moeshelf_default_theme Cookie）。
 *
 * 优先级：本机 localStorage → Cookie → 内置默认。没有本机选择的访客要跟随
 * 服务端设置；返回前用内置列表校验，避免脏 Cookie 让 resolveTheme 落到不存在的主题。
 */
function siteDefaultThemeId() {
  if (typeof document === 'undefined') return DEFAULT_THEME_ID
  try {
    const m = document.cookie.match(/(?:^|;\s*)(?:moeshelf|galworld)_default_theme=([^;]+)/)
    const id = m ? decodeURIComponent(m[1]).trim() : ''
    return BUILTIN_THEMES.some((t) => t.id === id) ? id : DEFAULT_THEME_ID
  } catch {
    return DEFAULT_THEME_ID
  }
}

const customThemes = ref([])
const currentId = ref(DEFAULT_THEME_ID)

// 等登录状态确定后再读本机主题。账号默认值只用于没有本机选择的浏览器。
export function initTheme(accountDefault, forced) {
  const stored = parseStoredTheme(migrateStorage(THEME_STORAGE_KEY, 'galworld.theme'))
  customThemes.value = loadCustom()
  currentId.value = forced || stored?.id || accountDefault || siteDefaultThemeId()
  // 首屏脚本在身份未知时写入的 CSS 变量不能残留到另一个账号的主题里。
  const style = document.documentElement.style
  for (const key of Array.from(style)) if (key.startsWith('--')) style.removeProperty(key)
  applyTheme(current.value)
}

const current = computed(() => resolveTheme(currentId.value, customThemes.value))
// 浅色主题统一排前面，深色排后面（含自定义主题）；同组内保持原顺序
const allThemes = computed(() => {
  const all = [...BUILTIN_THEMES, ...customThemes.value]
  return [
    ...all.filter((t) => (t.base || 'dark') === 'light'),
    ...all.filter((t) => (t.base || 'dark') !== 'light'),
  ]
})

function loadCustom() {
  try {
    const arr = JSON.parse(migrateStorage(CUSTOM_KEY, 'galworld.themes.custom') || '[]')
    return Array.isArray(arr) ? arr.filter((t) => t && t.id && t.vars) : []
  } catch {
    return []
  }
}

function persist() {
  localStorage.setItem(storageKey(CUSTOM_KEY), JSON.stringify(customThemes.value))
  localStorage.setItem(storageKey(THEME_STORAGE_KEY), JSON.stringify({
    id: current.value.id, name: current.value.name,
    base: current.value.base, vars: current.value.vars || {},
  }))
}

function setTheme(id) {
  currentId.value = id
  applyTheme(current.value)
  persist()
}

function saveCustom(theme) {
  const i = customThemes.value.findIndex((t) => t.id === theme.id)
  if (i >= 0) customThemes.value.splice(i, 1, theme)
  else customThemes.value.push(theme)
  setTheme(theme.id)
}

/**
 * 删除自定义主题。正在使用的主题拒绝删除（返回 false），
 * 由调用方提示「先切换到其它主题」——静默回退会让界面在用户没预期时换色。
 */
function removeCustom(id) {
  if (currentId.value === id) return false
  customThemes.value = customThemes.value.filter((t) => t.id !== id)
  persist()
  return true
}

export function useTheme() {
  return { current, currentId, customThemes, allThemes, setTheme, saveCustom, removeCustom }
}
