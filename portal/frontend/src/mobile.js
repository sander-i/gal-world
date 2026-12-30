/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

import { computed, ref } from 'vue'

/**
 * 全局移动端断点。
 *
 * 数值与 styles.css / index.html 里的 `@media (max-width: 700px)` 一致；
 * 三处必须同步——改这里而不改 CSS，会出现「JS 认为是移动端、布局还是桌面」
 * 的错位（例如 tabbar 显示了，主容器却没留底部空间）。
 */
export const MOBILE_BREAKPOINT = 700

/**
 * 当前是否移动端布局。
 *
 * 用 matchMedia 的 change 事件而不是 resize 监听：
 * resize 在拖动窗口、移动端地址栏收起/展开时会每帧触发，回调里读
 * `innerWidth` 会让布局在滚动过程中反复抖动；matchMedia 只在跨过断点时
 * 触发一次，语义也正好是「窄屏/宽屏」而不是「宽度变了多少」。
 *
 * 模块在 node --test 里会被直接 import，那里没有 window/matchMedia：
 * 用 typeof 守卫跳过初始化，isMobile 保持 false，调用方不需要额外判空。
 */
export const isMobile = ref(false)

/**
 * 把 MediaQueryList 的变化同步进目标 ref。
 *
 * 单独导出是为了能在单测里注入假 mql（node 环境没有 matchMedia），
 * 同时让模块顶层的初始化保持一行。返回解除订阅函数。
 */
export function bindMobileQuery(mql, target = isMobile) {
  if (!mql) return () => {}
  const apply = (e) => {
    target.value = e && typeof e.matches === 'boolean' ? e.matches : !!mql.matches
  }
  apply()
  const onChange = (e) => apply(e)
  // Safari 13 及更早只有已废弃的 addListener，保留兼容分支
  if (typeof mql.addEventListener === 'function') {
    mql.addEventListener('change', onChange)
    return () => mql.removeEventListener('change', onChange)
  }
  if (typeof mql.addListener === 'function') {
    mql.addListener(onChange)
    return () => mql.removeListener(onChange)
  }
  return () => {}
}

if (typeof window !== 'undefined' && typeof window.matchMedia === 'function') {
  // 初始值取 matches：首屏就是窄屏时不必等第一次 change 事件
  bindMobileQuery(window.matchMedia(`(max-width: ${MOBILE_BREAKPOINT}px)`))
}

/**
 * 手机横屏。
 *
 * 横屏后视口宽度会超过 700px（1080/3=360 竖屏 → 796 横屏），只看宽度的
 * `isMobile` 会翻成 false。游玩页的移动壳（顶栏、tap 层、虚拟按键）不能
 * 因此在横屏全屏时消失——那时页面上没有任何返回/关闭控件。
 *
 * 判定用「粗指针 + 矮视口」：触屏设备必为 coarse，手机横屏高度通常 ≤500px；
 * 桌面触屏（高视口）不会命中，桌面布局不受影响。
 */
export const isPhoneLandscape = ref(false)

if (typeof window !== 'undefined' && typeof window.matchMedia === 'function') {
  bindMobileQuery(
    window.matchMedia('(pointer: coarse) and (max-height: 500px)'),
    isPhoneLandscape,
  )
}

/**
 * 是否「手机形态」，与布局宽度脱钩。
 *
 * 布局仍按宽度断点走（横屏 796px 用桌面排版更合适），但「这是不是手机」
 * 决定的是功能可见性：维护入口、仅桌面适用的设置项、维护页守卫。
 * 手机横屏仍应隐藏维护入口、拦维护页，否则一旋转就能进 /admin。
 */
export const isPhoneLayout = computed(() => isMobile.value || isPhoneLandscape.value)
