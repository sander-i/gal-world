<!--
  SPDX-License-Identifier: MIT
  Copyright (c) 2026 sander
-->

<script setup>
/**
 * 运行中：跨设备共享的会话列表（MOBILE-PLAN §6.6）。
 *
 * 桌面端同样可用：这个列表回答的是「现在有哪些游戏在跑」，
 * 与屏幕宽度无关；移动端只是把它放进了底部 tab。
 *
 * 数据来自 /api/sessions/running，只含 RUNNING 条目。5 秒轮询：
 * 关闭游戏后要等游戏自己存盘退出（10~15s），靠轮询把条目自然摘掉，
 * 比本地先删再回滚更可靠。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api } from '../api'
import { confirmAction, notify } from '../feedback'
import { t } from '../i18n.js'
import { isPhoneLayout } from '../mobile.js'

const router = useRouter()

const items = ref([])
const loading = ref(true)
const error = ref('')
/** 正在关闭的条目 id：关闭接口要等游戏存盘退出，按钮期间显示进度文案 */
const closingIds = ref([])
let timer = null
let disposed = false

/** 状态文案：computed 而非常量，否则语言切换后不更新 */
const stateText = computed(() => ({
  RUNNING: t('运行中'),
  STOPPED: t('已停止'),
  FAILED: t('异常'),
  UNKNOWN: t('未知'),
  UNSUPPORTED: t('不支持'),
}))

function isClosing(item) {
  return closingIds.value.includes(item.id)
}

/**
 * 能否进入。
 *
 * viewing 为真表示另一台设备持有观看租约，硬进会被代理层拒绝，
 * 所以按钮直接禁用，避免用户点进游玩页再看到 403。
 *
 * streamReady 为假时不禁用：游玩页自己会显示「启动中」并等串流端口就绪，
 * 这里只给一句提示。直接禁用会让「进程已起、端口还没通」的几秒变成
 * 点了没反应，比进去等更糟。
 */
function canEnter(item) {
  return !item.viewing && !isClosing(item)
}

function enter(item) {
  if (!canEnter(item)) return
  router.push(`/play/${encodeURIComponent(item.id)}`)
}

async function closeItem(item) {
  const ok = await confirmAction(t('关闭「{0}」？游戏会自己存盘后退出。', item.name), {
    title: t('关闭游戏'),
    confirmText: t('关闭'),
  })
  if (!ok) return
  closingIds.value = [...closingIds.value, item.id]
  try {
    // 接口会等到游戏进程真正退出；期间列表项保持可见并显示「关闭中…」
    await api.stopGame(item.id)
    notify.success(t('游戏已关闭'))
  } catch (e) {
    notify.error(t('关闭失败：{0}', e.message))
  } finally {
    closingIds.value = closingIds.value.filter((id) => id !== item.id)
    // 关闭请求可能比离开页面还慢：卸载后不再补一次轮询
    if (!disposed) poll()
  }
}

/**
 * 拉一次列表。
 *
 * 页面不可见时直接跳过：手机切到后台后定时器本就会被浏览器节流，
 * 但切回前台的第一轮仍会打一次，显式判断可以避免后台耗流量。
 */
async function poll() {
  if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return
  try {
    const list = await api.runningSessions()
    if (disposed) return
    items.value = Array.isArray(list) ? list : []
    error.value = ''
  } catch (e) {
    if (disposed) return
    // 已有列表时偶发失败保留旧内容，避免维护窗口里整页闪成错误；
    // 首次加载失败才把错误铺到空态位置，并给重试按钮。
    if (!items.value.length) error.value = e.message
  } finally {
    if (!disposed) loading.value = false
  }
}

function reload() {
  loading.value = true
  error.value = ''
  poll()
}

/** 从后台切回前台立刻刷新一次，不必等下一个 5 秒周期 */
function onVisibility() {
  if (document.visibilityState === 'visible') poll()
}

onMounted(() => {
  poll()
  timer = setInterval(poll, 5000)
  document.addEventListener('visibilitychange', onVisibility)
})

onBeforeUnmount(() => {
  disposed = true
  clearInterval(timer)
  timer = null
  document.removeEventListener('visibilitychange', onVisibility)
})
</script>

<template>
  <div class="shell">
    <header class="topbar">
      <div class="brand">MOE <em>SHELF</em></div>
      <div class="spacer" />
      <!-- 窄屏导航由底部 tabbar 承担，顶栏只留设置入口（MOBILE-PLAN §6.2）；
           桌面没有 tabbar，保留回游戏库的链接 -->
      <router-link v-if="!isPhoneLayout" to="/" class="ghost-btn">{{ t("← 游戏库") }}</router-link>
      <router-link to="/settings" class="ghost-btn">{{ t("设置") }}</router-link>
    </header>

    <div class="section-head">
      <h2>{{ t("运行中") }}</h2>
      <span v-if="items.length" class="muted-sm">{{ t("共 {0} 个正在运行", items.length) }}</span>
    </div>

    <div v-if="loading" class="empty">{{ t("加载中…") }}</div>
    <div v-else-if="error" class="empty">
      <p>{{ t("加载失败：{0}", error) }}</p>
      <button class="btn sm" type="button" @click="reload">{{ t("重试") }}</button>
    </div>
    <div v-else-if="!items.length" class="empty">
      {{ t("暂无运行中的游戏。启动游戏后会出现在这里。") }}
    </div>
    <ul v-else class="running-list">
      <li v-for="item in items" :key="item.id" class="running-item">
        <div class="running-cover">
          <img
            v-if="item.cover"
            :src="item.cover"
            :alt="item.name"
            loading="lazy"
            decoding="async"
          />
          <span v-else class="running-initial">{{ (item.name || '?').slice(0, 1) }}</span>
          <span class="running-state" :class="item.state">
            {{ stateText[item.state] || item.state }}
          </span>
        </div>

        <div class="running-body">
          <div class="running-name">
            <img
              v-if="item.iconPath"
              :src="item.iconPath"
              class="running-icon"
              :alt="item.name"
              loading="lazy"
              decoding="async"
            />
            <span>{{ item.name }}</span>
          </div>

          <div class="running-note">
            <span v-if="item.viewing" class="running-viewing">{{ t("其他设备观看中") }}</span>
            <span v-else-if="!item.streamReady" class="muted-sm">{{ t("串流准备中…") }}</span>
          </div>

          <div class="running-actions">
            <button
              class="btn primary sm"
              type="button"
              :disabled="!canEnter(item)"
              :title="item.viewing
                ? t('其他设备观看中')
                : !item.streamReady ? t('串流准备中…') : ''"
              @click="enter(item)"
            >{{ t("进入") }}</button>
            <button
              class="btn"
              type="button"
              :disabled="isClosing(item)"
              @click="closeItem(item)"
            >{{ isClosing(item) ? t('关闭中…') : t('关闭') }}</button>
          </div>
        </div>
      </li>
    </ul>
  </div>
</template>

<style scoped>
/*
 * 页面级窄屏规则写在这里，不搬进 styles.css：运行中页是独立视图，
 * 布局只服务它自己，放在全局基座里会让人找不到出处。
 */
.running-list {
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 14px;
  margin: 0 0 24px;
  padding: 0;
}

.running-item {
  display: flex;
  gap: 16px;
  padding: 14px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
}

/* 固定 16:9：封面比例统一，列表不会因为封面宽高不同而参差 */
.running-cover {
  position: relative;
  flex: none;
  width: 220px;
  aspect-ratio: 16 / 9;
  display: grid;
  place-items: center;
  overflow: hidden;
  border-radius: 8px;
  background: var(--cover-gradient);
}

.running-cover img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.running-initial {
  font-size: 32px;
  color: var(--placeholder-ink);
  letter-spacing: .08em;
}

.running-state {
  position: absolute;
  top: 8px;
  left: 8px;
  padding: 2px 9px;
  border-radius: 999px;
  font-size: 11.5px;
  border: 1px solid transparent;
  backdrop-filter: blur(6px);
}

.running-state.RUNNING {
  background: var(--ok-soft);
  color: var(--ok);
  border-color: var(--ok-line);
}

.running-state.STOPPED {
  background: var(--muted-soft-bg);
  color: var(--muted);
  border-color: var(--muted-soft-line);
}

.running-state.FAILED {
  background: var(--err-soft);
  color: var(--err);
  border-color: var(--err-line);
}

.running-state.UNKNOWN,
.running-state.UNSUPPORTED {
  background: var(--warn-soft);
  color: var(--warn);
  border-color: var(--warn-line);
}

.running-body {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
  flex: 1;
}

.running-name {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  font-weight: 600;
  word-break: break-word;
}

.running-icon {
  width: 20px;
  height: 20px;
  object-fit: contain;
  border-radius: 4px;
}

.running-note {
  min-height: 18px;
  font-size: 12.5px;
}

.running-viewing {
  color: var(--warn);
}

.running-actions {
  display: flex;
  gap: 10px;
  margin-top: auto;
}

/* 窄屏：封面压到整行宽度，按钮平分整行，拇指好点 */
@media (max-width: 700px) {
  .running-item {
    flex-direction: column;
    gap: 12px;
  }

  .running-cover {
    width: 100%;
  }

  .running-actions {
    gap: 8px;
  }

  .running-actions .btn {
    flex: 1;
  }
}
</style>
