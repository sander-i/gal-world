/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

/*
 * 首页 / 列表 / 详情 / 卡片的移动端适配是纯模板与 CSS 行为，node --test 里
 * 没有 DOM，无法渲染断言。这里用源码契约测试锁住最容易在后续改动中
 * 回退的几条硬性要求（对应 MOBILE-PLAN §6.3–§6.5）：
 *   - 移动规则必须包在 700px 媒体查询里，桌面端不能被波及；
 *   - 推荐条数随断点变化，三处（请求数 / 骨架 / 文案）不能再出现写死的 10；
 *   - 卡片次要信息在窄屏隐藏、按钮 ≥ 40px；
 *   - 灯箱的左右滑动只在 touchend 判定，不能在 touchmove 里吞掉纵向滚动。
 *
 * 这些是结构约束，不是实现细节：只要行为仍成立，怎么写都通过。
 */
const src = (rel) => readFileSync(new URL(`../src/${rel}`, import.meta.url), 'utf8')

/** 取出文件中所有 `@media (max-width: 700px) { ... }` 段（含嵌套大括号） */
function mobileBlocks(css) {
  const blocks = []
  const re = /@media\s*\(max-width:\s*700px\)\s*\{/g
  let m
  while ((m = re.exec(css))) {
    let depth = 1
    let i = re.lastIndex
    while (i < css.length && depth > 0) {
      if (css[i] === '{') depth += 1
      else if (css[i] === '}') depth -= 1
      i += 1
    }
    blocks.push(css.slice(m.index, i))
  }
  return blocks
}

/** 去掉所有 700px 媒体查询段后的剩余样式：桌面规则只能来自这里 */
function desktopCss(css) {
  return mobileBlocks(css).reduce((acc, block) => acc.replace(block, ''), css)
}

test('首页推荐条数：桌面 10、手机 6，且按手机形态计算而非常量', () => {
  const file = src('views/LibraryView.vue')
  assert.match(file, /DESKTOP_RECOMMEND_COUNT\s*=\s*10/)
  assert.match(file, /MOBILE_RECOMMEND_COUNT\s*=\s*6/)
  // 横屏手机是桌面排版但仍是手机，用 isPhoneLayout 而非只看宽度
  assert.match(file, /isPhoneLayout\.value\s*\?\s*MOBILE_RECOMMEND_COUNT\s*:\s*DESKTOP_RECOMMEND_COUNT/)
  // 旧的写死常量不能再被引用（含骨架 v-for 与文案占位）
  assert.doesNotMatch(file, /\bRECOMMEND_COUNT\b/)
})

test('首页骨架条数与文案占位都跟随 recommendCount', () => {
  const file = src('views/LibraryView.vue')
  assert.match(file, /v-for="i in recommendCount"/)
  assert.match(file, /t\("按推荐算法排序的前 \{0\} 款", recommendCount\)/)
})

test('首页推荐图 sizes 带 700px 段，移动端按 50vw 取图', () => {
  const file = src('views/LibraryView.vue')
  assert.match(file, /sizes="\(max-width: 700px\) 50vw, \(max-width: 1100px\) 25vw, 300px"/)
})

test('首页 Hero 移动规则全在 700px 内：竖向排列、按钮全宽', () => {
  const css = src('views/LibraryView.vue')
  const blocks = mobileBlocks(css).join('\n')
  assert.match(blocks, /\.hero\[data-size="medium"\]\s*\{[^}]*grid-template-columns:\s*1fr/)
  assert.match(blocks, /\.hero-actions\s*\{[^}]*flex-direction:\s*column/)
  assert.match(blocks, /\.hero-actions \.hero-cta\s*\{[^}]*width:\s*100%/)
  // 桌面端不能出现这些覆盖（否则窄屏判断就白做了）
  const desktop = desktopCss(css)
  assert.doesNotMatch(desktop, /\.hero-actions\s*\{[^}]*flex-direction:\s*column/)
})

test('列表页密度：手机形态固定 compact 但不改用户存的 density', () => {
  const file = src('views/GameListView.vue')
  assert.match(file, /isPhoneLayout\.value\s*\?\s*'compact'\s*:\s*density\.value/)
  // 模板里两处网格都用生效密度
  const hits = file.match(/:data-density="effectiveDensity"/g) || []
  assert.equal(hits.length, 2, '骨架网格与真实网格都要用 effectiveDensity')
  // 密度切换按钮在手机形态隐藏（横屏手机也不显示）
  assert.match(file, /v-if="!isPhoneLayout"\s+class="seg density-seg"/)
})

test('列表页移动规则：两列、隐藏内部滚动、chip 横向滚动', () => {
  const blocks = mobileBlocks(src('views/GameListView.vue')).join('\n')
  assert.match(blocks, /grid-template-columns:\s*repeat\(2,\s*minmax\(150px,\s*1fr\)\)/)
  assert.match(blocks, /\.list-fixed\s*\{\s*display:\s*contents/)
  assert.match(blocks, /overflow-x:\s*auto/)
  assert.match(blocks, /-webkit-overflow-scrolling:\s*touch/)
})

test('详情页隐藏编辑入口且只在窄屏收起', () => {
  const file = src('views/GameView.vue')
  // 入口用手机形态条件控制（横屏手机同样隐藏），且登录后仅管理员可见
  assert.match(file, /v-if="!isPhoneLayout && \(!auth\.enforcing \|\| auth\.user\?\.role === 'ADMIN'\)"[\s\S]{0,200}编辑此游戏/)
})

test('详情页移动规则都在 700px 内', () => {
  const css = src('views/GameView.vue')
  const blocks = mobileBlocks(css).join('\n')
  assert.match(blocks, /\.hero-left \.sub/)
  assert.match(blocks, /\.hero-left \.stat\s*\{/)
})

test('卡片窄屏隐藏公司 / 标签 / 分辨率，保留时长，按钮抬到 lg', () => {
  const blocks = mobileBlocks(src('components/GameCard.vue')).join('\n')
  for (const cls of ['.card-company', '.card-localization', '.card-tags', '.card-res']) {
    assert.ok(blocks.includes(cls), `窄屏应隐藏 ${cls}`)
  }
  // 时长与分辨率同处一行，只藏分辨率那一段，别把累计游玩也藏了
  assert.ok(!/\.card-meta\s*\{[^}]*display:\s*none/.test(blocks), '累计游玩时长不应被隐藏')
  assert.match(blocks, /\.mini-btn\s*\{[^}]*height:\s*var\(--ctl-h-lg\)/)
})

test('灯箱滑动只在 touchend 判定，不在 touchmove 里 preventDefault', () => {
  const file = src('components/MediaLightbox.vue')
  assert.match(file, /@touchstart\.passive="onTouchStart"/)
  assert.match(file, /@touchend\.passive="onTouchEnd"/)
  // 阈值与横向主导判定
  assert.match(file, /SWIPE_MIN\s*=\s*40/)
  assert.match(file, /Math\.abs\(dx\)\s*<=\s*Math\.abs\(dy\)/)
  // 视频上不响应滑动（让原生进度条手势可用）
  assert.match(file, /current\.value\.video\)\s*return/)
  // 滑动收尾的补发 click 不能把灯箱关掉
  assert.match(file, /suppressClick/)
  // 背景判定挂在整层上：单张图时 .ml-body 只剩图片大小，点四周暗色区域要能关闭
  assert.match(file, /@click="onRootClick"/)
  assert.match(file, /closest\?\.\('\.ml-media, \.ml-head, \.ml-nav, \.ml-foot'\)/)
})

test('灯箱箭头在窄屏叠加安全区', () => {
  const blocks = mobileBlocks(src('components/MediaLightbox.vue')).join('\n')
  assert.match(blocks, /\.ml-prev\s*\{[^}]*env\(safe-area-inset-left\)/)
  assert.match(blocks, /\.ml-next\s*\{[^}]*env\(safe-area-inset-right\)/)
})
