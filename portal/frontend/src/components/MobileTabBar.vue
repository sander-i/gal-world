<!--
  SPDX-License-Identifier: MIT
  Copyright (c) 2026 sander
-->

<script setup>
import UserMenu from './UserMenu.vue'
/**
 * 移动端底部导航：首页 / 全部游戏 / 运行中。
 *
 * 只在窄屏渲染（v-if 由 App.vue 按 isMobile 控制），桌面端连 DOM 都不出现，
 * 不靠 CSS 隐藏——底部固定条在桌面会遮住内容，也没有对应布局规则。
 *
 * 「运行中」的数量角标来自 /api/sessions/running，5 秒轮询一次。
 * 页面不可见时跳过请求：手机切到后台后浏览器会限制定时器，但切回来的第一轮
 * 仍会打一次；显式判 visibilityState 可以避免「后台省电期间还在耗流量」。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api } from '../api.js'
import { t } from '../i18n.js'

const route = useRoute()
const runningCount = ref(0)
let timer = null
let disposed = false

/**
 * 标签文案走 computed 而不是普通数组：t() 读 messages.value，
 * 包进 computed 后切换语言会重新求值；在 setup 里直接算一次会把文案冻住。
 */
const tabs = computed(() => [
  { to: '/', name: 'library', label: t('首页'), icon: '⌂' },
  { to: '/games', name: 'games', label: t('全部游戏'), icon: '▤' },
  { to: '/running', name: 'running', label: t('运行中'), icon: '▶' },
])

/** 拉一次运行中会话数；失败静默保留上一次的值 */
async function poll() {
  // 运行中页面自己有同样的轮询：两个 5 秒定时器同时请求会白白翻倍
  if (route.name === 'running') return
  if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return
  try {
    const list = await api.runningSessions()
    if (disposed) return
    runningCount.value = Array.isArray(list) ? list.length : 0
  } catch {
    // 维护期 / 后端未就绪：角标保持原值，不弹错
  }
}

/** 当前 tab 是否高亮：按 name 比，/game/:id 这类子页面不点亮任何 tab */
function active(name) {
  return route.name === name
}

onMounted(() => {
  poll()
  timer = setInterval(poll, 5000)
})

// 从「运行中」离开时补一次：那一页由 RunningView 自己轮询，角标可能停在旧值
watch(() => route.name, (name, prev) => {
  if (prev === 'running' && name !== 'running') poll()
})

onBeforeUnmount(() => {
  disposed = true
  clearInterval(timer)
  timer = null
})
</script>

<template>
  <nav class="mobile-tabbar" :aria-label="t('主导航')">
    <router-link
      v-for="tab in tabs"
      :key="tab.name"
      :to="tab.to"
      class="mobile-tab"
      :class="{ active: active(tab.name) }"
      :aria-current="active(tab.name) ? 'page' : undefined"
    >
      <span class="mobile-tab-icon" aria-hidden="true">{{ tab.icon }}</span>
      <span class="mobile-tab-label">{{ tab.label }}</span>
      <span
        v-if="tab.name === 'running' && runningCount > 0"
        class="mobile-tab-badge"
        :aria-label="t('运行中的游戏：{0}', runningCount)"
      >{{ runningCount > 99 ? '99+' : runningCount }}</span>
    </router-link>
    <UserMenu />
  </nav>
</template>
