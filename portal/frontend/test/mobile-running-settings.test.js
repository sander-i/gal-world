/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

/*
 * 运行中页与设置页的移动端形态是模板 / CSS 行为，node --test 里没有 DOM，
 * 无法渲染断言。这里锁住最容易在后续改动中回退的硬性要求：
 *   - 运行中页：5 秒轮询、不可见时跳过、卸载清定时器、viewing 禁用进入、
 *     关闭走二次确认；页面不依赖 GameCard。
 *   - 设置页：移动端隐藏的区块用 v-if 包住（代码保留，桌面不变）、
 *     令牌区块不预填明文、站点默认主题只在桌面出现。
 * 这些是结构约束，不是实现细节：行为仍成立时怎么写都通过。
 */
const src = (rel) => readFileSync(new URL(`../src/${rel}`, import.meta.url), 'utf8')

const running = src('views/RunningView.vue')
const settings = src('views/SettingsView.vue')

test('运行中页：5 秒轮询、不可见跳过、卸载清理', () => {
  assert.match(running, /setInterval\(poll,\s*5000\)/)
  assert.match(running, /visibilityState\s*!==\s*'visible'/)
  assert.match(running, /onBeforeUnmount\(\(\) => \{[\s\S]*clearInterval\(timer\)/)
  assert.match(running, /api\.runningSessions\(\)/)
})

test('运行中页：viewing 时禁用进入，进入指向 /play', () => {
  assert.match(running, /item\.viewing/)
  assert.match(running, /其他设备观看中/)
  assert.match(running, /\/play\/\$\{encodeURIComponent\(item\.id\)\}/)
})

test('运行中页：关闭走统一确认框，不自己造弹窗', () => {
  assert.match(running, /confirmAction\(/)
  assert.match(running, /api\.stopGame\(/)
  // 自造遮罩会绕开主题与 Esc 处理，出现原生 confirm 同样不允许
  assert.doesNotMatch(running, /\bwindow\.confirm\(/)
})

test('运行中页：不借用首页 / 列表专用的 GameCard', () => {
  assert.doesNotMatch(running, /GameCard/)
})

test('设置页：手机形态隐藏的区块都保留代码，只用 v-if 收起', () => {
  for (const id of ['features', 'switch-mode', 'canvas-calibrate', 'idle-stop',
    'cg-sound', 'rotation-toggle', 'media-default']) {
    assert.match(
      settings,
      new RegExp(`<section v-if="!isPhoneLayout" id="${id}"`),
      `#${id} 必须用 v-if="!isPhoneLayout" 包住且保留原区块（横屏手机同样隐藏）`,
    )
  }
})

test('设置页：站点默认主题只在桌面显示，名称走 themeName', () => {
  assert.match(settings, /<template v-if="!isPhoneLayout">[\s\S]*站点默认主题/)
  assert.match(settings, /BUILTIN_THEMES/)
  assert.match(settings, /themeName\(th\)/)
  assert.match(settings, /defaultTheme/)
})

test('设置页：令牌输入不回显明文，状态只用已配置 / 未配置', () => {
  assert.match(settings, /const writeToken = ref\(''\)/)
  assert.match(settings, /type="password"/)
  assert.match(settings, /autocomplete="off"/)
  assert.match(settings, /t\('已配置'\)/)
  assert.match(settings, /t\('未配置'\)/)
  // 旧文案「填写后本区块会隐藏…到「后台管理」页」必须改掉，否则与新 403 提示矛盾
  assert.doesNotMatch(settings, /之后如需修改请到「后台管理」页/)
})

test('设置页：令牌区块移动端始终显示，桌面端保持旧收起规则', () => {
  // 移动端：后台管理被拦，必须常驻入口；登录模块启用后写令牌失效，区块收起
  assert.match(settings, /const showWriteToken = computed\(\(\) => !auth\.enforcing && \(isPhoneLayout\.value/)
  // 桌面端：本机填过 / 配了部署令牌且未启写保护时收起（与改造前一致）
  assert.match(settings, /!writeTokenConfigured\.value/)
  assert.match(settings, /<section v-if="showWriteToken" id="access" class="panel">/)
})
