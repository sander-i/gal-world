<!--
  SPDX-License-Identifier: MIT
  Copyright (c) 2026 sander
-->

<script setup>
/**
 * 媒体灯箱：图片放大 / 视频播放，← → 切换，Esc 或点背景关闭。
 * 只负责展示，不感知上传与排序。
 */
import { t } from '../i18n.js'
import { computed, onBeforeUnmount, ref, watch } from 'vue'

const props = defineProps({
  visible: { type: Boolean, default: false },
  /** [{ key, url, poster, video, filename }] */
  items: { type: Array, default: () => [] },
  index: { type: Number, default: 0 },
})
const emit = defineEmits(['update:visible', 'update:index'])

const videoEl = ref(null)

const current = computed(() => props.items[props.index] || null)
const count = computed(() => props.items.length)

function close() {
  stopVideo()
  clearTimeout(suppressTimer)
  suppressClick = false
  emit('update:visible', false)
}

function step(delta) {
  if (count.value <= 1) return
  stopVideo()
  emit('update:index', (props.index + delta + count.value) % count.value)
}

function stopVideo() {
  const v = videoEl.value
  if (v) {
    try {
      v.pause()
      v.removeAttribute('src')
      v.load()
    } catch {
      // 忽略卸载失败
    }
  }
}

function onKey(e) {
  if (!props.visible) return
  if (e.key === 'Escape') {
    e.preventDefault()
    close()
  } else if (e.key === 'ArrowLeft') {
    e.preventDefault()
    step(-1)
  } else if (e.key === 'ArrowRight') {
    e.preventDefault()
    step(1)
  }
}

function lock(on) {
  document.body.style.overflow = on ? 'hidden' : ''
}

/**
 * 触摸滑动切换（MOBILE-PLAN §6.5）。
 *
 * 只记录起点、在 touchend 判断位移：不在 touchmove 里 preventDefault，
 * 否则会一并吞掉纵向滚动（图片长于视口时需要能上下拖）与视频控件手势。
 * 判定条件同时要求「横向位移 > 40px」且「横向明显大于纵向」，斜着滑不切换。
 *
 * 视频上不响应滑动：横向拖拽在原生视频控件里是进度条/快进手势，
 * 抢过来会让用户无法拖进度。图片才启用。
 */
const SWIPE_MIN = 40
let touchStart = null
/**
 * 刚完成一次滑动后要吞掉紧随其后的 click。
 *
 * 触摸设备在横向滑动结束后仍会补发一次 click（不是滚动，元素也不可横向滚动），
 * 若这次 click 落在背景区，关闭逻辑会把灯箱关掉。
 * 在 touchend 里置位、由紧随的 click 消费；同时加 400ms 兜底复位——
 * 浏览器没有补发 click 时（合成事件/部分 WebView），标记不会一直悬着吞掉
 * 用户下一次真正想关闭的点击。
 */
let suppressClick = false
let suppressTimer = null

function armSuppressClick() {
  suppressClick = true
  clearTimeout(suppressTimer)
  suppressTimer = setTimeout(() => { suppressClick = false }, 400)
}

function onTouchStart(e) {
  // 多指（缩放）不参与切换
  if (e.touches.length !== 1) { touchStart = null; return }
  const t = e.touches[0]
  touchStart = { x: t.clientX, y: t.clientY }
}

function onTouchEnd(e) {
  if (!touchStart || !current.value || current.value.video) return
  const t = e.changedTouches && e.changedTouches[0]
  if (!t) return
  const dx = t.clientX - touchStart.x
  const dy = t.clientY - touchStart.y
  touchStart = null
  if (Math.abs(dx) < SWIPE_MIN || Math.abs(dx) <= Math.abs(dy)) return
  armSuppressClick()
  // 左滑（dx<0）看下一项，右滑看上一项
  step(dx < 0 ? 1 : -1)
}

/** 点背景关闭；滑动收尾的那次 click 不当作「点背景」 */
function onBodyClick() {
  if (suppressClick) { suppressClick = false; return }
  close()
}

/**
 * 整层点击判定。
 *
 * 不能只在 .ml-body 上用 @click.self：单张 16:9 图时 .ml-body 会被图片撑到
 * 只剩内容大小，四周暗色区域属于外层的 .media-lightbox，点到那里不触发。
 * 这里按「点的不是媒体/标题栏/箭头/底注」来判定背景。
 */
function onRootClick(e) {
  if (e.target.closest?.('.ml-media, .ml-head, .ml-nav, .ml-foot')) return
  onBodyClick()
}

watch(() => props.visible, (on) => {
  lock(on)
  if (on) document.addEventListener('keydown', onKey)
  else {
    document.removeEventListener('keydown', onKey)
    stopVideo()
  }
})

// 列表被清空（例如后台刷新）时自动关闭，避免锁住滚动却看不到内容
watch(() => props.items.length, (len) => {
  if (props.visible && !len) close()
})

onBeforeUnmount(() => {
  document.removeEventListener('keydown', onKey)
  lock(false)
})
</script>

<template>
  <Teleport to="body">
    <div v-if="visible && current" class="media-lightbox" role="dialog" aria-modal="true" :aria-label="t('媒体预览')" @click="onRootClick">
      <div class="ml-head">
        <span class="ml-file">{{ current.filename }}</span>
        <span class="ml-idx">{{ index + 1 }} / {{ count }}</span>
        <button class="ml-close" type="button" :title="t('关闭（Esc）')" @click="close">×</button>
      </div>

      <div
        class="ml-body"
        @touchstart.passive="onTouchStart"
        @touchend.passive="onTouchEnd"
      >
        <video
          v-if="current.video && current.url"
          ref="videoEl"
          :src="current.url"
          class="ml-media"
          controls
          autoplay
          muted
          playsinline
        />
        <img
          v-else
          :src="current.url || current.poster || ''"
          class="ml-media"
          :alt="current.filename"
        >
      </div>

      <template v-if="count > 1">
        <button class="ml-nav ml-prev" type="button" :title="t('上一项（←）')" @click="step(-1)">‹</button>
        <button class="ml-nav ml-next" type="button" :title="t('下一项（→）')" @click="step(1)">›</button>
      </template>
      <div class="ml-foot">{{ t("← / → 切换 · Esc 关闭") }}</div>
    </div>
  </Teleport>
</template>

<style scoped>
/*
 * 移动端（MOBILE-PLAN §6.5）：左右箭头贴边时可能落在刘海 / 圆角外，
 * 叠加安全区把按钮推进可视区。scoped 选择器带 data 属性，特异性高于
 * styles.css 里的 .ml-prev / .ml-next，无需 !important。
 * 桌面端（>700px）保持全局原值。
 */
@media (max-width: 700px) {
  .ml-prev { left: calc(12px + env(safe-area-inset-left)); }
  .ml-next { right: calc(12px + env(safe-area-inset-right)); }
  /* 箭头更大更好点，同时避免与画面边缘过近 */
  .ml-nav { width: 48px; height: 48px; }
  /* 底部说明给 tabbar 之外的手势条留位置 */
  .ml-foot { bottom: calc(16px + env(safe-area-inset-bottom)); }
}
</style>
