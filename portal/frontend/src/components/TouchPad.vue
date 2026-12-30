<!--
  SPDX-License-Identifier: MIT
  Copyright (c) 2026 sander
-->

<script setup>
/**
 * 移动端虚拟按键（兜底输入层）。
 *
 * 真机是否已经支持 Selkies 原生触摸尚未验证（MOBILE-PLAN 的 P0），所以这一层
 * 默认关闭，由用户在移动顶栏「更多」里显式打开（开关存 localStorage）。
 *
 * 做法：向同源 iframe 的文档里派发合成的 pointer / mouse / keyboard 事件。
 * 串流页经门户 `/stream/<id>/` 反向代理，与门户同源，`contentDocument` 可读，
 * 不需要 postMessage 中转；直接派发在光标命中的元素上（Selkies 的输入层
 * `#overlayInput` 覆盖整块画面），和真实输入走同一批监听器。
 *
 * 已知限制：虚拟键盘只发按键事件，不经过输入法，**不支持中文输入**。
 */
import { computed, onBeforeUnmount, ref } from 'vue'
import { t } from '../i18n.js'
import { moveCursor } from '../play-mobile.js'

const props = defineProps({
  /** 同源 iframe 元素；未载入时为空 */
  frame: { type: Object, default: null },
})

const emit = defineEmits(['escape'])

/** 虚拟光标位置（iframe 内部 CSS 像素），进入时放在画面中心 */
const cursor = ref({ x: 0, y: 0 })
/** Ctrl 是「按一下保持」而不是长按：手指没法一边按住一边点触控板 */
const ctrlOn = ref(false)
/** 触控板手势状态 */
let dragging = false
let lastX = 0
let lastY = 0
let moved = 0

const TAP_SLOP = 8

function iframeWin() {
  try {
    return props.frame?.contentWindow || null
  } catch {
    return null
  }
}

function iframeDoc() {
  try {
    return props.frame?.contentDocument || null
  } catch {
    return null
  }
}

function viewport() {
  const doc = iframeDoc()
  return {
    width: doc?.documentElement?.clientWidth || props.frame?.clientWidth || 1,
    height: doc?.documentElement?.clientHeight || props.frame?.clientHeight || 1,
  }
}

/** 光标下的元素；取不到时退回文档根，保证事件一定进到 iframe */
function targetAt(x, y) {
  const doc = iframeDoc()
  if (!doc) return null
  try {
    return doc.elementFromPoint(x, y) || doc.body || doc.documentElement
  } catch {
    return doc.body || doc.documentElement
  }
}

/** 派发鼠标类事件；pointer 与 mouse 两套都发，兼顾 Selkies 的两条监听路径 */
function sendPointer(type, x, y, buttons) {
  const win = iframeWin()
  const target = targetAt(x, y)
  if (!win || !target) return
  const base = {
    bubbles: true,
    cancelable: true,
    composed: true,
    clientX: x,
    clientY: y,
    button: 0,
    buttons,
    view: win,
  }
  try {
    if (typeof win.PointerEvent === 'function') {
      target.dispatchEvent(new win.PointerEvent(type, {
        ...base,
        pointerId: 1,
        pointerType: 'mouse',
        isPrimary: true,
      }))
    }
    const mouseType = type.replace('pointer', 'mouse')
    target.dispatchEvent(new win.MouseEvent(mouseType, base))
  } catch {
    // iframe 已卸载：忽略
  }
}

function centerCursor() {
  const vp = viewport()
  cursor.value = { x: Math.round(vp.width / 2), y: Math.round(vp.height / 2) }
}

function clickAtCurrent() {
  const { x, y } = cursor.value
  sendPointer('pointermove', x, y, 0)
  sendPointer('pointerdown', x, y, 1)
  sendPointer('pointerup', x, y, 0)
  // click 是 pointer 系列之外的事件，单独补一条
  const win = iframeWin()
  const target = targetAt(x, y)
  try {
    target?.dispatchEvent(new win.MouseEvent('click', {
      bubbles: true, cancelable: true, clientX: x, clientY: y, button: 0, view: win,
    }))
  } catch {
    // 忽略
  }
}

// ---------------- 触控板 ----------------

function onPadDown(e) {
  const el = e.currentTarget
  try {
    el.setPointerCapture?.(e.pointerId)
  } catch {
    // 老浏览器没有指针捕获：用 document 监听兜底
  }
  dragging = true
  moved = 0
  lastX = e.clientX
  lastY = e.clientY
  if (!cursor.value.x && !cursor.value.y) centerCursor()
}

function onPadMove(e) {
  if (!dragging) return
  const dx = e.clientX - lastX
  const dy = e.clientY - lastY
  if (!dx && !dy) return
  lastX = e.clientX
  lastY = e.clientY
  moved += Math.abs(dx) + Math.abs(dy)
  cursor.value = moveCursor(cursor.value, dx, dy, viewport())
  sendPointer('pointermove', cursor.value.x, cursor.value.y, 0)
}

function onPadUp(e) {
  if (!dragging) return
  dragging = false
  try {
    e.currentTarget.releasePointerCapture?.(e.pointerId)
  } catch {
    // 忽略
  }
  // 位移很小视为点击：拖动一段距离后松手不该顺手点一下游戏
  if (moved < TAP_SLOP) clickAtCurrent()
}

/**
 * 手势被系统取消（来电、通知下拉、浏览器接管）：只复位状态，绝不补发点击。
 * 取消发生时用户的手指可能已经离开触控板，补一下点到游戏里就是误操作。
 */
function onPadCancel(e) {
  if (!dragging) return
  dragging = false
  try {
    e.currentTarget.releasePointerCapture?.(e.pointerId)
  } catch {
    // 忽略
  }
}

function onPadClickButton() {
  // 首次直接点「点击」时把光标放到画面中心，而不是左上角 (0,0)
  if (!cursor.value.x && !cursor.value.y) centerCursor()
  clickAtCurrent()
}

// ---------------- 虚拟键 ----------------

const KEY_CODES = {
  Escape: 27,
  Enter: 13,
  ' ': 32,
  Control: 17,
}

/** 优先派发到 iframe 内的焦点元素；没有焦点时给文档根，事件靠冒泡到达监听器 */
function keyTarget() {
  const doc = iframeDoc()
  if (!doc) return null
  const active = doc.activeElement
  if (active && active !== doc.body) return active
  return doc.documentElement || doc.body
}

function sendKey(type, key) {
  const win = iframeWin()
  const target = keyTarget()
  if (!win || !target) return
  const code = KEY_CODES[key] || 0
  try {
    target.dispatchEvent(new win.KeyboardEvent(type, {
      key,
      code: key === ' ' ? 'Space' : key,
      keyCode: code,
      which: code,
      ctrlKey: ctrlOn.value || key === 'Control',
      bubbles: true,
      cancelable: true,
      composed: true,
      view: win,
    }))
  } catch {
    // iframe 已卸载：忽略
  }
}

/** 点一下 = 按下并立即抬起；需要长按的游戏请用 Ctrl 保持 */
function tapKey(key) {
  sendKey('keydown', key)
  sendKey('keyup', key)
}

function onEscape() {
  tapKey('Escape')
  emit('escape')
}

/** Ctrl 保持：开时发 keydown 并一直按住，关时补 keyup，避免 iframe 里卡住修饰键 */
function toggleCtrl() {
  ctrlOn.value = !ctrlOn.value
  sendKey(ctrlOn.value ? 'keydown' : 'keyup', 'Control')
}

function resetCtrl() {
  if (!ctrlOn.value) return
  ctrlOn.value = false
  sendKey('keyup', 'Control')
}

onBeforeUnmount(() => {
  // 组件收起时把按住的修饰键还回去，否则游戏里会一直处于 Ctrl 按下状态
  resetCtrl()
})

const hint = computed(() => t('虚拟按键发送的是按键事件，不支持中文输入法。'))
</script>

<template>
  <div class="touchpad" @contextmenu.prevent>
    <div
      class="touchpad-pad"
      :aria-label="t('触控板：拖动移动光标，轻点点击')"
      @pointerdown.prevent="onPadDown"
      @pointermove.prevent="onPadMove"
      @pointerup.prevent="onPadUp"
      @pointercancel="onPadCancel"
    >
      <span class="touchpad-hint">{{ t("拖动移动光标 · 轻点左键") }}</span>
    </div>

    <div class="touchpad-keys">
      <button class="btn sm" type="button" @click="clickAtCurrent">{{ t("点击") }}</button>
      <button class="btn sm" type="button" @click="onEscape">Esc</button>
      <button class="btn sm" type="button" @click="tapKey('Enter')">Enter</button>
      <button
        class="btn sm"
        type="button"
        :aria-pressed="ctrlOn"
        :class="{ on: ctrlOn }"
        @click="toggleCtrl"
      >Ctrl</button>
      <button class="btn sm" type="button" @click="tapKey(' ')">{{ t("空格") }}</button>
    </div>

    <p class="touchpad-note">{{ hint }}</p>
  </div>
</template>

<style scoped>
/*
 * 压在画面底部的半透明输入层。颜色只用主题变量：它位于游戏画面上，
 * 与顶栏一样走 media 系列固定深色，不跟随浅色主题。
 */
.touchpad {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 5;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px calc(10px + env(safe-area-inset-right))
    calc(10px + env(safe-area-inset-bottom)) calc(10px + env(safe-area-inset-left));
  background: var(--media-glass-soft);
  border-top: 1px solid var(--media-line);
  touch-action: none;
  -webkit-user-select: none;
  user-select: none;
}

.touchpad-pad {
  position: relative;
  height: 96px;
  border: 1px dashed var(--media-line);
  border-radius: var(--radius);
  background: color-mix(in srgb, var(--media-glass-strong) 60%, transparent);
  display: grid;
  place-items: center;
  touch-action: none;
}

.touchpad-hint {
  color: var(--media-ink);
  font-size: 12px;
  pointer-events: none;
}

.touchpad-keys {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.touchpad-keys .btn {
  flex: 1 1 auto;
  min-width: 56px;
  height: var(--ctl-h-md);
  font-size: var(--ctl-fs-md);
}

.touchpad-keys .btn:active {
  transform: translateY(1px);
}

.touchpad-keys .btn.on {
  border-color: var(--media-accent);
  color: var(--media-accent);
}

.touchpad-note {
  margin: 0;
  color: var(--media-ink);
  font-size: 11.5px;
  line-height: 1.5;
}
</style>
