<!--
  SPDX-License-Identifier: MIT
  Copyright (c) 2026 sander
-->

<script setup>
/**
 * 移动端拦截维护类页面的提示页。
 *
 * 由 router.js 的全局守卫跳到 /desktop-only；不直接渲染组件而是走真实路由，
 * 是为了刷新后仍停在这里（SpaFallbackController 需要登记该路径）。
 *
 * 文案里不写具体是哪个页面被拦：守卫只带 meta，没有页面名；要显示得让
 * 每条路由再维护一个标题，收益不值这份维护成本。
 */
import { t } from '../i18n.js'
import { useRouter } from 'vue-router'

const router = useRouter()

/**
 * 回上一页。
 *
 * 不能直接用 history.back()：守卫用 replace 把被拦的维护页换成了本页，
 * 所以「上一页」通常也是 /desktop-only（用户连点两个维护入口时），
 * 再 back 会停在原地，看起来像按钮坏了。改为「有真实来源就回，
 * 否则回首页」，来源由 router 的 history state 判断。
 */
function goBack() {
  const from = window.history.state?.back
  if (from && from !== '/desktop-only') {
    router.back()
  } else {
    router.push('/')
  }
}
</script>

<template>
  <div class="shell">
    <section class="panel desktop-only-panel">
      <h1>{{ t("请用桌面端浏览器打开") }}</h1>
      <p class="muted-sm">
        {{ t("该页面包含表格编辑、拖拽排序等维护操作，窄屏下无法正常使用。请改用电脑浏览器访问。") }}
      </p>
      <div class="actions">
        <button class="btn" type="button" @click="goBack">{{ t("返回上一页") }}</button>
        <router-link to="/" class="btn primary sm">{{ t("回首页") }}</router-link>
      </div>
    </section>
  </div>
</template>
