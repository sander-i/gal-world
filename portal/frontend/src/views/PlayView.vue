<!--
  SPDX-License-Identifier: MIT
  Copyright (c) 2026 sander
-->

<script setup>
import { onLocaleChange, t } from '../i18n.js'
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, inMaintenanceWindow, isMaintenanceError, getWriteToken, onMaintenance } from '../api'
import { formatPlaytime } from '../format'
import { PHASES, phaseLabel, bootPercent, nextPercent, bootDecision,
  interruptionFor, isCleanExit } from '../play-boot'
import { streamFitStyle, topGuardRect, WINDOW_SAMPLE_DELAYS,
  WINDOW_STABLE_AFTER_MS, sameWindowRect, DEFAULT_TOPBAR_PX, topbarHeight }
  from '../play-crop'
import { playBackTarget } from '../play-origin'
import { canvasAutoCalibrate } from '../feature-flags'
import { buildSample, postTelemetry } from '../play-telemetry'
import { notify } from '../feedback'
import { beginClose } from '../closing'
import { useLatency } from '../use-latency'
import { latencyTone } from '../latency'
import { isMobile as viewportMobile, isPhoneLandscape } from '../mobile.js'
import {
  LEASE_REFRESH_MS, getViewClientId, defaultSessionStorage, defaultLocalStorage,
  leaseFailure, releaseLeaseBeacon, readTouchpadEnabled, writeTouchpadEnabled,
  createWakeLock,
} from '../play-mobile'
import TouchPad from '../components/TouchPad.vue'

const props = defineProps({ id: { type: String, required: true } })
const router = useRouter()
const route = useRoute()

/**
 * 是否用移动壳。
 *
 * 与全局的 isMobile 不同：游玩页横屏后宽度会超过 700px，但仍是手机——
 * 只看宽度会让顶栏/关闭/虚拟按键在横屏全屏时全部卸载，页面上没有控件可用。
 * 所以再并上「粗指针 + 矮视口」的横屏判定。
 */
const isMobile = computed(() => viewportMobile.value || isPhoneLandscape.value)

/** 左上角返回：从哪来回哪去；直接访问地址时回首页 */
const back = computed(() => playBackTarget(route))

function backToSource() {
  router.push({ path: back.value.path, query: back.value.query })
}

/**
 * 页面形态：
 * idle | booting | playing | not-started | stopped | crashed | error | occupied
 *
 * 用单一 view 而不是多个布尔量：启动、崩溃、停止是互斥状态，
 * 多布尔量很容易拼出「既在加载又显示崩溃」这种矛盾画面。
 *
 * occupied 是「另一台设备正在观看」：串流被租约拦下，不加载 iframe，
 * 也不轮询会话——那台设备关掉游戏时，这里的轮询会误判成「游戏已停止」。
 */
const view = ref('idle')
const game = ref(null)
const phase = ref('prepare')
const percent = ref(0)
const showFrame = ref(false)
const frame = ref(null)
const playedSeconds = ref(0)
const busy = ref(false)
const sessionState = ref('UNKNOWN')
const diagnostics = ref(null)
const diagLoading = ref(false)
const cardMessage = ref('')
const showBar = ref(true)
const stage = ref(null)
const viewport = ref(null)
const winRect = ref(null)
const isFullscreen = ref(false)
const isImmersive = ref(false)
const calibrating = ref(false)
const autoCalibrating = ref(false)
let autoCalibrateRunning = false
let autoCalibrateAllowed = false
let autoCalibrateTimer = null
let pageGone = false
let telemetryTimer = null
const TELEMETRY_MS = 10_000

const fullscreenActive = computed(() => isFullscreen.value || isImmersive.value)
const playing = computed(() => view.value === 'playing')

// ---------------- 移动端状态 ----------------

/**
 * 顶栏高度（像素）。
 *
 * 真实高度由 CSS 变量 `--play-topbar-h` 提供（桌面 44px、移动端 56px），
 * 这里测量顶栏元素的实际高度；元素渲染不出来时退回读变量。
 * 两处同源（变量），改高度只改样式，`centerStream` 不用再写死数字。
 */
const topbarH = ref(DEFAULT_TOPBAR_PX)
const wrapEl = ref(null)
const mobileBarEl = ref(null)

function measureTopbar() {
  const rect = mobileBarEl.value?.getBoundingClientRect?.()
  if (rect && rect.height > 0) {
    topbarH.value = Math.round(rect.height)
    return
  }
  // 移动顶栏不渲染（全屏/加载中）时读 CSS 变量；量不到再用 44 兜底
  try {
    topbarH.value = topbarHeight(getComputedStyle(wrapEl.value))
  } catch {
    topbarH.value = DEFAULT_TOPBAR_PX
  }
}

/** 旋转屏幕/跨过断点时顶栏高度会变（移动 56 / 桌面 44），重新量一次并重算裁剪 */
function onWindowResize() {
  measureTopbar()
  fitStage()
}

/** 移动端顶栏显隐：点画面切换，3 秒后自动隐藏 */
const mobileBarVisible = ref(true)
const mobileMenuOpen = ref(false)
let mobileBarTimer = null
const MOBILE_BAR_HIDE_MS = 3000

/** 横屏全屏遮罩：自动全屏被拒（没有用户手势）时显示，等一次真实点击 */
const needFullscreenGesture = ref(false)

/** 观看租约状态：idle | acquiring | held | conflict | denied | bypass */
const leaseState = ref('idle')
const leaseClientId = ref('')
let leaseTimer = null
/**
 * 串流 403 后的「重新申请租约」冷却。
 *
 * 403 可能只是门户重启把内存租约清掉了（浏览器还留着旧 Cookie），重申请一次
 * 就能恢复。但若租约确实被别人占着，重申请会 409 并弹占用卡；若代理层持续
 * 403 而申请又成功（配置错误等），无冷却会变成 403→重载→403 的死循环。
 */
const LEASE_RECOVER_COOLDOWN_MS = 15_000
let lastLeaseRecoverAt = 0

/** 断网重连提示 */
const offline = ref(false)

/**
 * 维护提示。
 *
 * 全局 MaintenanceOverlay 挂在 App 根节点，全屏时不在渲染树里；游玩页自己
 * 在 stage 内再提示一条，全屏下也能看到「门户正在更新维护」。
 */
const maintenanceHint = ref(false)
let maintenanceTimer = null

function showMaintenanceHint() {
  maintenanceHint.value = true
  clearTimeout(maintenanceTimer)
  maintenanceTimer = setTimeout(() => { maintenanceHint.value = false }, 10_000)
}

// 任何 API 请求进入维护期都会广播；订阅后只在游玩页内提示，不弹全局遮罩
const stopMaintenanceWatch = onMaintenance(showMaintenanceHint)

/** iframe 的重建令牌：断网重连时换 key 强制重新握手 WebSocket */
const frameKey = ref(0)

/** 虚拟按键：默认关闭，用户在「更多」里显式打开 */
const touchpadOn = ref(false)

/** Wake Lock 句柄 */
const wakeLock = createWakeLock({
  request: () => {
    try {
      if (typeof navigator === 'undefined' || !navigator.wakeLock) return null
      return navigator.wakeLock.request('screen')
    } catch {
      // 非安全上下文（局域网 http）会抛：静默降级
      return null
    }
  },
})

/** 移动端顶栏标题：游戏名过长时由 CSS 省略 */
const topTitle = computed(() => game.value?.name || props.id)

/** 顶部栏正中的时延：只在真正进入画面后采集 */
const { latency } = useLatency(playing)

const HEARTBEAT_MS = 20_000
const POLL_MS = 3_000
const BOOT_TIMEOUT_MS = 120_000

let heartbeatTimer = null
let pollTimer = null
let bootTimer = null
let bootToken = 0
let phaseStartedAt = 0
let phaseExpectedMs = 0
let bootDeadline = 0

/**
 * 串流地址。
 *
 * Linux（Selkies）：走门户自己的反向代理 /stream/<id>/。
 * Windows（Moonlight Web）：后端给 streamUrl，所有会话共用同一个地址；
 * 后端返回 localhost/127.0.0.1 时换成当前页面主机名。
 */
const streamUrl = computed(() => {
  if (!game.value) return ''
  const given = game.value.streamUrl
  if (given) return rewriteLoopback(given)
  return `/stream/${encodeURIComponent(props.id)}/`
})

function rewriteLoopback(url) {
  try {
    const u = new URL(url)
    if (u.hostname === 'localhost' || u.hostname === '127.0.0.1' || u.hostname === '::1') {
      u.hostname = location.hostname
      return u.toString()
    }
    return url
  } catch {
    return url
  }
}

const stateText = computed(() => ({
  booting: t('启动中'),
  playing: t('运行中'),
  'not-started': t('未启动'),
  stopped: t('已停止'),
  crashed: t('异常终止'),
  error: t('连接失败'),
  occupied: t('其他设备观看中'),
  denied: t('观看权限被拒绝'),
}[view.value] || '—'))

const stateTone = computed(() => ({
  booting: 'booting',
  playing: 'running',
  crashed: 'error',
  error: 'error',
  occupied: 'error',
  denied: 'error',
}[view.value] || ''))

/** 空状态卡片：computed 而非常量，否则语言切换后不更新 */
const cards = computed(() => ({
  'not-started': {
    tone: 'muted',
    icon: '⏸',
    title: t('游戏未启动'),
    desc: t('当前会话没有在运行。启动后即可进入游戏，或先回详情页查看状态。'),
    primary: t('立即启动'),
  },
  stopped: {
    tone: 'muted',
    icon: '⏹',
    title: t('游戏已停止'),
    desc: t('会话已结束，可能是空闲超时自动停止，或已在其它页面停止。'),
    primary: t('重新启动'),
  },
  crashed: {
    tone: 'error',
    icon: '!',
    title: t('游戏异常终止'),
    desc: t('游戏自己退出或崩溃了。未存档的游戏进度可能丢失，存档可在详情页恢复。'),
    primary: t('重新启动'),
  },
  error: {
    tone: 'error',
    icon: '!',
    title: t('无法进入游戏'),
    desc: '',
    primary: t('重试'),
  },
  // 租约被占：不加载 iframe，也不提供「重新启动」——那会在别的设备正在
  // 游玩时重启游戏，把对方的进度踢掉。只给「重试」（重新申请租约）与返回。
  occupied: {
    tone: 'error',
    icon: '⇄',
    title: t('其他设备正在观看'),
    desc: t('同一游戏同一时间只能在一台设备上观看。请在那台设备上退出，或稍后重试。'),
    primary: t('重试'),
  },
  // 403：租约接口被写接口令牌拦下（后端 409 才是「被别的设备占用」）。
  // 不能复用 occupied 的文案：把令牌问题说成「别人在看」会让用户徒劳地等。
  denied: {
    tone: 'error',
    icon: '🔒',
    title: t('无法申请观看权限'),
    desc: t('服务端启用了写接口令牌。请到「设置」页填写令牌后重试。'),
    primary: t('重试'),
  },
}))

/** 诊断显示退出码 0 且无信号：是正常退出，不是红色崩溃 */
const cleanExitCard = computed(() => ({
  tone: 'muted',
  icon: '⏹',
  title: t('游戏已退出'),
  desc: t('游戏已正常退出，未检测到崩溃。存档可在详情页管理。'),
  primary: t('重新启动'),
}))

const card = computed(() => {
  if (view.value === 'crashed' && isCleanExit(diagnostics.value)) return cleanExitCard.value
  return cards.value[view.value] || null
})
const cardDesc = computed(() => {
  const base = card.value?.desc || ''
  return [base, cardMessage.value].filter(Boolean).join(' ')
})

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

// ---------------- 观看租约 ----------------
//
// 代理层（StreamProxyController / StreamWsBridge）默认校验 Cookie，所以
// 租约不只是移动端的事：桌面端不申请租约，iframe 会直接 403。
// 但租约接口本身是「增强」：老后端没有这些接口（404）、维护期 5xx、断网时
// 一律放行，退回引入租约之前的行为——否则升级顺序错一步，所有串流都打不开。

/** 申请租约；返回 'held' | 'conflict' | 'denied' | 'bypass' */
async function acquireLease() {
  if (!leaseClientId.value) {
    leaseClientId.value = getViewClientId(defaultSessionStorage())
  }
  const clientId = leaseClientId.value
  if (!clientId) {
    // sessionStorage 不可用（隐私模式）且生成也失败：不拿租约也能看
    leaseState.value = 'bypass'
    return 'bypass'
  }
  leaseState.value = 'acquiring'
  try {
    await api.acquireViewLease(props.id, clientId)
    leaseState.value = 'held'
    startLeaseTimer()
    return 'held'
  } catch (e) {
    const kind = leaseFailure(e)
    if (kind === 'conflict' || kind === 'denied') {
      leaseState.value = kind === 'conflict' ? 'conflict' : 'denied'
      stopLeaseTimer()
      return kind
    }
    leaseState.value = 'bypass'
    stopLeaseTimer()
    return 'bypass'
  }
}

/** 心跳续期；409 说明租约已被别的设备接管 */
async function refreshLease() {
  if (leaseState.value !== 'held' && leaseState.value !== 'bypass') return leaseState.value
  const clientId = leaseClientId.value
  if (!clientId) return leaseState.value
  try {
    await api.refreshViewLease(props.id, clientId)
    if (leaseState.value === 'bypass') leaseState.value = 'held'
    return 'held'
  } catch (e) {
    const kind = leaseFailure(e)
    if (kind === 'conflict' || kind === 'denied') {
      onLeaseConflict(kind)
      return kind
    }
    // 网络抖动 / 维护期：保留当前状态，下一轮再试（TTL 还有 60 秒余量）
    return leaseState.value
  }
}

/**
 * 租约被别人拿走：停掉画面与轮询，显示占用卡。
 *
 * 不保留正在跑的 iframe：它会对 403 的串流反复重连，既白耗流量又把日志刷满。
 * 用户拿到租约后点「重试」，重走一遍启动流程即可。
 */
function onLeaseConflict(kind = 'conflict') {
  if (pageGone) return
  leaseState.value = kind === 'denied' ? 'denied' : 'conflict'
  stopLeaseTimer()
  stopPolling()
  stopHeartbeat()
  stopTelemetry()
  wakeLock.release()
  // 启动循环可能还在跑：作废当前 token，否则它下一轮会把 iframe 又打开
  bootToken++
  clearBootTimers()
  showFrame.value = false
  cursorObserver?.disconnect()
  cursorObserver = null
  // 不论当前在启动、游玩还是空状态卡，统一换成占用/拒绝卡：
  // 继续停在原状态上会保留「重新启动」等入口，误点会踢掉正在看的那台设备
  view.value = blockedView(kind)
}

function startLeaseTimer() {
  stopLeaseTimer()
  leaseTimer = setInterval(() => {
    // 页面隐藏时不续期：让 90 秒 TTL 自然过期，另一台设备才能接管
    if (document.visibilityState !== 'visible') return
    refreshLease()
  }, LEASE_REFRESH_MS)
}

function stopLeaseTimer() {
  if (leaseTimer) {
    clearInterval(leaseTimer)
    leaseTimer = null
  }
}

/**
 * 释放租约。
 *
 * 用 keepalive fetch 而不是 sendBeacon：释放是 DELETE + JSON body，
 * sendBeacon 只能发 POST，发出去后端也收不到 body（缺 clientId）。
 * 不 await：卸载路径上等不了，失败由服务端 90 秒 TTL 兜底。
 */
function releaseLease() {
  stopLeaseTimer()
  if (!leaseClientId.value) return
  releaseLeaseBeacon(props.id, leaseClientId.value, { token: getWriteToken() })
  leaseState.value = 'idle'
}

/** 占用卡上的「重试」：重新申请，成功就重走启动流程 */
async function retryLease() {
  if (busy.value) return
  busy.value = true
  try {
    const r = await acquireLease()
    if (r === 'held' || r === 'bypass') {
      await startBoot(autoCalibrateAllowed)
    } else {
      view.value = r === 'denied' ? 'denied' : 'occupied'
    }
  } finally {
    busy.value = false
  }
}

/**
 * 租约被拦时该显示哪张卡。
 *
 * 409 是「别的设备在看」，403 是「写接口令牌没填」——两种情况用户要做的事
 * 完全不同，混用文案会让令牌问题看起来像等一会儿就好。
 */
function blockedView(result) {
  return result === 'denied' ? 'denied' : 'occupied'
}

/**
 * 串流 403 探测。
 *
 * iframe 里被 403 拦下时页面是空的，父页面读不到状态码；这里在 iframe 载入后
 * 补一次带 Range 的 GET（只取首字节），按状态码区分「租约失效」与「还没起来」。
 * 同源请求会带上 HttpOnly 的租约 Cookie，正是代理层校验的东西。
 */
async function probeStreamAccess() {
  try {
    const res = await fetch(streamUrl.value, {
      method: 'GET',
      cache: 'no-store',
      credentials: 'same-origin',
      headers: { Range: 'bytes=0-0' },
    })
    if (res.status !== 403 || pageGone) return
    // 403 有两种来源：门户重启清空了内存租约（浏览器旧 Cookie 随即失效），
    // 或者真的被另一台设备接管。先重新申请一次——重启场景下这一步就能恢复，
    // 不要直接弹「别人在看」。冷却窗口防止 403→重载→403 的死循环。
    if (Date.now() - lastLeaseRecoverAt < LEASE_RECOVER_COOLDOWN_MS) {
      onLeaseConflict()
      return
    }
    lastLeaseRecoverAt = Date.now()
    const r = await acquireLease()
    if (pageGone) return
    if (r === 'held' || r === 'bypass') {
      await reloadStream()
    } else if (r === 'conflict' || r === 'denied') {
      onLeaseConflict(r)
    }
  } catch {
    // 断网由 offline 事件处理，这里不当作租约问题
  }
}

// ---------------- 移动端：顶栏 / 全屏 / 重连 ----------------

/** 点画面：显隐顶栏，并在显示后 3 秒自动隐藏 */
function toggleMobileBar() {
  mobileBarVisible.value = !mobileBarVisible.value
  mobileMenuOpen.value = false
  scheduleMobileBarHide()
}

function scheduleMobileBarHide() {
  clearTimeout(mobileBarTimer)
  mobileBarTimer = null
  if (!isMobile.value || !mobileBarVisible.value) return
  // 菜单展开时不自动隐藏：用户正在选，突然消失会误触画面
  if (mobileMenuOpen.value) return
  mobileBarTimer = setTimeout(() => {
    mobileBarVisible.value = false
  }, MOBILE_BAR_HIDE_MS)
}

/**
 * stage 上的指针按下：把隐藏的顶栏唤回来。
 *
 * 游玩中 iframe 会吞掉点击，顶栏显隐由注入 iframe 的监听负责；但未启动 /
 * 启动失败 / 占用卡这些状态没有 iframe，顶栏 3 秒自动隐藏后就再也点不出来。
 */
function onStagePointerDown(e) {
  if (!isMobile.value || mobileBarVisible.value) return
  if (e.target?.closest?.('.play-bar')) return
  showMobileBar()
}

function showMobileBar() {
  if (!isMobile.value) return
  mobileBarVisible.value = true
  scheduleMobileBarHide()
}

/** 关闭「更多」菜单后重新开始 3 秒倒计时 */
function closeMobileMenu() {
  mobileMenuOpen.value = false
  scheduleMobileBarHide()
}

/**
 * 自动全屏 + 横屏锁。
 *
 * 浏览器要求 requestFullscreen 在用户手势里调用；进入游玩页是路由跳转，
 * 多数浏览器会拒绝。失败时把「横屏全屏」按钮亮出来，等用户点一次。
 * 桌面上不主动全屏——那会打断既有的鼠标操作习惯。
 */
async function tryAutoFullscreen() {
  if (!isMobile.value || pageGone) return
  if (fullscreenActive.value) return
  const ok = await enterFullscreen()
  needFullscreenGesture.value = !ok
  if (ok) scheduleMobileBarHide()
}

/** 移动端「更多」菜单项：全屏失败时亮出「横屏全屏」按钮 */
async function mobileFullscreen() {
  closeMobileMenu()
  if (fullscreenActive.value) return exitFullscreen()
  const ok = await enterFullscreen()
  needFullscreenGesture.value = !ok
  if (ok) scheduleMobileBarHide()
}

/** 关闭入口：移动端先确认，桌面保持原来的一键关闭 */
const confirmClose = ref(false)

function requestClose() {
  closeMobileMenu()
  if (isMobile.value) {
    confirmClose.value = true
    return
  }
  closeGame()
}

function confirmCloseNow() {
  confirmClose.value = false
  closeGame()
}

/** 虚拟按键开关：默认关闭，写 localStorage 记住选择 */
function toggleTouchpad() {
  touchpadOn.value = !touchpadOn.value
  writeTouchpadEnabled(defaultLocalStorage(), touchpadOn.value)
}

/** 断网：显示「重新连接」；重连要重新取租约，旧 Cookie 可能已经过期 */
function reconnect() {
  offline.value = false
  // 正在玩：只重载画面，不重走启动进度；其它状态（启动中 / 占用卡）整体重来
  if (view.value === 'playing') reloadStream()
  else load()
}

async function reloadStream() {
  const r = await acquireLease()
  if (r === 'conflict' || r === 'denied') {
    if (!pageGone) view.value = blockedView(r)
    return
  }
  showFrame.value = false
  await nextTick()
  // 换 key 强制重建 iframe：只改 src 在部分浏览器里不会重新握手 WebSocket
  frameKey.value++
  showFrame.value = true
  await nextTick()
  fitStage()
  // 重载后同样要补一次 403 探测：租约可能在这期间失效，否则页面停在空白
  probeStreamAccess()
}

function onOffline() {
  // 桌面端不显示重连层：保留引入移动端改造之前的断线表现
  if (!isMobile.value) return
  offline.value = true
  // 断网时租约续不上，先停心跳，避免恢复后一屏过期请求
  stopLeaseTimer()
}

function onOnline() {
  if (!isMobile.value) return
  offline.value = false
  if (view.value === 'playing') reloadStream()
  else if (view.value === 'booting') load()
  else if (view.value === 'occupied' || view.value === 'denied') retryLease()
}


async function beat() {
  try {
    const r = await api.heartbeat(props.id)
    playedSeconds.value = r.totalSeconds
  } catch {
    // 心跳失败不打断游玩，下一轮再试
  }
}

async function leave() {
  try {
    await api.leave(props.id)
  } catch {
    // 后端会用心跳超时兜底
  }
}

/** 只在真正在玩/正在启动时才算游玩时长 */
function canHeartbeat() {
  return view.value === 'playing' || view.value === 'booting'
}

function stopHeartbeat() {
  if (heartbeatTimer) {
    clearInterval(heartbeatTimer)
    heartbeatTimer = null
  }
}

function updatePresence() {
  const active = document.visibilityState === 'visible' && canHeartbeat()
  if (active) {
    if (!heartbeatTimer) {
      beat()
      heartbeatTimer = setInterval(beat, HEARTBEAT_MS)
    }
  } else {
    const had = !!heartbeatTimer
    stopHeartbeat()
    if (had) leave()
  }
}

/**
 * iframe 内的光标兜底。
 *
 * 正常路径：Selkies 以 controller 角色连上游，inputAttached=true，
 * 它自己的 cursorDiv 会渲染远端光标（能跟随游戏内光标形状）。
 *
 * 这里只在「远端光标数据缺失」时兜底：那种情况下 Selkies 会写内联
 *   element.style.setProperty('cursor', 'none', 'important')
 * 内联 !important 优先级高于样式表 !important，只能靠 JS 清掉。
 */
let cursorObserver = null

function fixCursor() {
  const doc = frame.value?.contentDocument
  if (!doc) return

  const styleId = 'moeshelf-cursor-fix'
  if (!doc.getElementById(styleId)) {
    const s = doc.createElement('style')
    s.id = styleId
    s.textContent = 'html, body, canvas, video { cursor: default !important; }'
    doc.head.appendChild(s)
  }

  const clearInline = () => {
    for (const el of doc.querySelectorAll('[style*="cursor"]')) {
      if (el.style.cursor === 'none') el.style.removeProperty('cursor')
    }
  }
  clearInline()

  cursorObserver?.disconnect()
  let fixing = false
  cursorObserver = new MutationObserver((records) => {
    if (fixing) return
    fixing = true
    try {
      for (const r of records) {
        if (r.type === 'attributes' && r.attributeName === 'style') {
          const el = r.target
          if (el.style && el.style.cursor === 'none') el.style.removeProperty('cursor')
        }
      }
    } finally {
      fixing = false
    }
  })
  cursorObserver.observe(doc.documentElement, {
    attributes: true,
    attributeFilter: ['style'],
    subtree: true,
  })
}

// ---------------- 启动进度 ----------------

function clearBootTimers() {
  if (bootTimer) {
    clearInterval(bootTimer)
    bootTimer = null
  }
}

function setPhase(p, expectedMs) {
  phase.value = p
  phaseStartedAt = performance.now()
  phaseExpectedMs = expectedMs
  percent.value = nextPercent(p, percent.value)
}

function tickBoot() {
  if (view.value !== 'booting') return
  percent.value = Math.max(percent.value,
    bootPercent(phase.value, performance.now() - phaseStartedAt, phaseExpectedMs))
  if (performance.now() > bootDeadline) {
    failBoot(t('连接超时：串流服务在 2 分钟内没有就绪。'))
  }
}

async function startBoot(startedByUser = false) {
  // 租约被占时绝不启动串流：另一台设备正在看，这里再挂 iframe 只会拿到 403，
  // 还会因为反复重连把日志刷满。
  if (leaseState.value === 'conflict' || leaseState.value === 'denied') {
    view.value = blockedView(leaseState.value)
    return
  }
  autoCalibrateAllowed = startedByUser
  const token = ++bootToken
  // 用户主动启动失败时的持久提示：失败后回到「未启动」卡，只在 toast 里报错
  // 会让用户错过（3 秒后消失），也解释不了为什么按钮弹回原样。
  const startFailedMsg = startedByUser
    ? t('游戏没能启动，可能缺少可执行文件或运行环境。请检查游戏配置后重试。')
    : ''
  clearBootTimers()
  stopPolling()
  stopHeartbeat()
  diagnostics.value = null
  cardMessage.value = ''
  showFrame.value = false
  percent.value = 0
  phase.value = 'prepare'
  view.value = 'booting'
  bootDeadline = performance.now() + BOOT_TIMEOUT_MS
  bootTimer = setInterval(tickBoot, 200)
  setPhase('prepare', 2500)

  let st
  try {
    st = await api.session(props.id)
  } catch (e) {
    // 平台更新/重启期间后端不可用：交给维护遮罩，不要当作启动失败
    if (isMaintenanceError(e)) {
      showMaintenanceHint()
      return
    }
    if (token === bootToken) failBoot(t('读取会话状态失败：{0}', e.message))
    return
  }
  if (token !== bootToken || view.value !== 'booting') return

  sessionState.value = st.state
  // 非 RUNNING 一律不自动启动：未启动 → not-started，异常 → crashed。
  // 显式启动后的 UNKNOWN 是 systemd 瞬时值，继续等待，不能弹回未启动。
  const decision = bootDecision(st, startedByUser)
  if ((decision === 'crashed' || decision === 'halt') && inMaintenanceWindow()) {
    // 平台刚重启完，状态可能是瞬时的；继续按启动中等待
    setPhase('start', 4000)
  } else if (decision === 'crashed' || decision === 'halt') {
    await haltNotRunning(token, st, startFailedMsg)
    return
  }

  beat()
  updatePresence()
  setPhase('start', 4000)

  while (token === bootToken && view.value === 'booting') {
    try {
      st = await api.session(props.id)
    } catch {
      await sleep(1000)
      continue
    }
    if (token !== bootToken || view.value !== 'booting') return
    sessionState.value = st.state
    const decision = bootDecision(st, startedByUser)
    // 刚经历平台重启时，systemd 可能瞬时给出 FAILED；先等维护窗口过去再判定
    if (decision === 'crashed' && inMaintenanceWindow()) {
      await sleep(1000)
      continue
    }
    if (decision === 'crashed') {
      await haltNotRunning(token, st, t('游戏在启动过程中异常终止。'))
      return
    }
    if (decision === 'halt') {
      await haltNotRunning(token, st, startFailedMsg)
      return
    }
    if (decision === 'running' && st.streamReady) break
    if (phase.value === 'start' && performance.now() - phaseStartedAt > 4000) {
      setPhase('stream', 8000)
    }
    await sleep(1000)
  }
  if (token !== bootToken || view.value !== 'booting') return

  // 会话确认在跑、马上要挂 iframe：这时才申请租约（MOBILE-PLAN §6.7）。
  // 被别的设备占着就不加载 iframe，直接给占用卡；403 另给令牌提示卡。
  const lease = await acquireLease()
  if (token !== bootToken || view.value !== 'booting') return
  if (lease === 'conflict' || lease === 'denied') {
    clearBootTimers()
    view.value = blockedView(lease)
    return
  }

  setPhase('player', 12_000)
  showFrame.value = true
  nextTick(fitStage)
  // iframe 载入后补一次 403 探测：被代理层拒绝时页面是空白，父页面读不到状态码
  probeStreamAccess()
}

function onFrameLoad() {
  fitStage()
  fixCursor()                       // 每次 iframe 载入都必须兜底
  watchInnerFullscreen()
  watchTopGuard()
  watchInnerTap()
  // iframe 内部脚本错误（Selkies 客户端崩溃/解码异常）也上报
  try {
    const w = frame.value?.contentWindow
    w?.addEventListener('error', onPageError)
    w?.addEventListener('unhandledrejection', onPageError)
  } catch {
    // 跨域或已卸载：忽略
  }
  if (view.value !== 'booting') return
  setPhase('frame', 10_000)
  waitForFirstFrame()
}

/**
 * 移动端「点画面显隐顶栏」。
 *
 * iframe 会吞掉所有指针事件，父页面的 `.play-stage` 收不到点击，所以把监听
 * 挂到同源的 iframe 文档上（capture + passive，不改动事件本身，Selkies 与
 * 游戏照常收到这一下点击）。桌面端不挂，鼠标逻辑保持原样。
 */
let innerTapHandler = null
let innerTapWindow = null
let innerCtxHandler = null

function watchInnerTap() {
  if (!isMobile.value) return
  const w = frame.value?.contentWindow
  if (!w) return
  unwatchInnerTap()
  innerTapHandler = () => toggleMobileBar()
  // 长按菜单同理：只在移动端拦，桌面右键保持浏览器默认
  innerCtxHandler = (e) => e.preventDefault()
  try {
    // 手势屏蔽必须注入 iframe 自己的文档：外层 stage 的 touch-action 管不到
    // iframe 内部。只关掉双击缩放/下拉刷新，不碰 Selkies 的指针事件。
    const doc = w.document
    if (!doc.getElementById('moeshelf-mobile-guard')) {
      const s = doc.createElement('style')
      s.id = 'moeshelf-mobile-guard'
      s.textContent = 'html, body { touch-action: manipulation !important;'
        + ' overscroll-behavior: none !important; }'
      doc.head.appendChild(s)
    }
    doc.addEventListener('pointerdown', innerTapHandler, { capture: true, passive: true })
    doc.addEventListener('contextmenu', innerCtxHandler, { capture: true })
    innerTapWindow = w
  } catch {
    // 跨域：忽略
  }
}

function unwatchInnerTap() {
  if (!innerTapWindow) return
  try {
    innerTapWindow.document.removeEventListener('pointerdown', innerTapHandler, { capture: true })
    innerTapWindow.document.removeEventListener('contextmenu', innerCtxHandler, { capture: true })
  } catch {
    // 已卸载：忽略
  }
  innerTapHandler = null
  innerCtxHandler = null
  innerTapWindow = null
}

/**
 * 跟随 iframe 内部视口的变化重算裁剪。
 *
 * Selkies 自己界面里的「全屏」走的是 iframe 内部的 Fullscreen API，被全屏的
 * 是内部的 `documentElement`：按全屏规范，顶层文档里的全屏元素会变成 iframe
 * 元素本身，尺寸由浏览器的 `:fullscreen` 样式接管，内部视口随之变大。外层
 * 收不到内部尺寸变化的事件，只有内部的 `fullscreenchange` 能感知，收到后按
 * 新尺寸重算。
 *
 * 不监听内部 `resize`：`centerStream` 会主动往 iframe 里 dispatch 一次 resize
 * 让 Selkies 重新量几何，监听它就成了自激循环。
 */
let innerFsHandler = null

function watchInnerFullscreen() {
  const doc = frame.value?.contentDocument
  if (!doc) return
  unwatchInnerFullscreen()
  innerFsHandler = () => {
    fitStage()
  }
  try {
    doc.addEventListener('fullscreenchange', innerFsHandler)
    doc.addEventListener('webkitfullscreenchange', innerFsHandler)
  } catch {
    // 跨域：忽略
  }
}

function unwatchInnerFullscreen() {
  if (!innerFsHandler) return
  const doc = frame.value?.contentDocument
  try {
    doc?.removeEventListener('fullscreenchange', innerFsHandler)
    doc?.removeEventListener('webkitfullscreenchange', innerFsHandler)
  } catch {
    // 已卸载：忽略
  }
  innerFsHandler = null
}

function waitForFirstFrame() {
  const doc = frame.value?.contentDocument
  if (!doc) { finishBoot(); return }   // 跨域无法探测，加载完成即就绪
  const token = bootToken
  const deadline = performance.now() + 12_000
  const check = () => {
    if (token !== bootToken || view.value !== 'booting') return
    const canvas = doc.querySelector('canvas')
    const video = doc.querySelector('video')
    const ready = (canvas && canvas.width > 0 && canvas.height > 0)
      || (video && video.videoWidth > 0)
    // 有些编码路径没有任何可探测的媒体元素；超时后按就绪收尾，
    // 否则进度条会永远停在 99%，用户以为卡死。
    if (ready || performance.now() > deadline) {
      finishBoot()
      return
    }
    setTimeout(check, 250)
  }
  check()
}

function finishBoot() {
  clearBootTimers()
  percent.value = 100
  sessionState.value = 'RUNNING'
  view.value = 'playing'
  startPolling()
  updatePresence()
  refreshWindowRect()
  startTelemetry()
  // 移动端：进入画面后取 Wake Lock，并尝试自动全屏（多半会被拒，交给遮罩）
  if (isMobile.value) {
    wakeLock.acquire()
    tryAutoFullscreen()
  }
  // 只在“本次由用户启动”的会话上自动校准：已经在跑的游戏重启会丢失进度
  if (autoCalibrateAllowed) {
    clearTimeout(autoCalibrateTimer)
    // 等窗口居中稳定后再测量；校准会重启会话，由 startBoot 重新接管画面
    autoCalibrateTimer = setTimeout(maybeAutoCalibrate, 1500)
  }
}

function failBoot(message) {
  bootToken++
  clearBootTimers()
  showFrame.value = false
  stopHeartbeat()
  wakeLock.release()
  leave()
  sendTelemetry('boot_failed', message)
  cardMessage.value = message
  view.value = 'error'
}

/** 启动阶段发现会话不在运行：崩溃 / 未启动分开呈现 */
async function haltNotRunning(token, st, message = '') {
  if (token !== bootToken) return
  clearBootTimers()
  showFrame.value = false
  stopHeartbeat()
  wakeLock.release()
  // 会话已经不在跑：没有画面可看，别再占着观看租约
  releaseLease()
  leave()
  if (st.crashed || st.state === 'FAILED') {
    cardMessage.value = message
    view.value = 'crashed'
    await loadDiagnostics()
  } else {
    // 用户主动点过启动、但会话最终是 STOPPED（缺本体、环境不满足）：
    // 状态卡要留下原因，否则按钮弹回原样，用户以为点击没生效。
    cardMessage.value = message
    view.value = 'not-started'
  }
}

// ---------------- 会话轮询 ----------------

function startPolling() {
  stopPolling()
  pollTimer = setInterval(pollSession, POLL_MS)
}

function stopPolling() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

async function pollSession() {
  if (view.value !== 'playing') return
  if (document.visibilityState !== 'visible') return
  let st
  try {
    st = await api.session(props.id)
  } catch {
    return
  }
  if (view.value !== 'playing') return
  sessionState.value = st.state
  const interruption = interruptionFor(st)
  // 平台重启刚恢复时，systemd 可能瞬时返回 FAILED；此时不能判为游戏崩溃
  if (interruption === 'crashed' && inMaintenanceWindow()) return
  if (interruption === 'crashed') {
    stopPolling()
    stopHeartbeat()
    wakeLock.release()
    showFrame.value = false
    cursorObserver?.disconnect()
    cardMessage.value = ''
    view.value = 'crashed'
    await loadDiagnostics()
    leave()
    return
  }
  if (interruption === 'stopped') {
    stopPolling()
    stopHeartbeat()
    wakeLock.release()
    showFrame.value = false
    cursorObserver?.disconnect()
    view.value = 'stopped'
    leave()
  }
}

async function loadDiagnostics() {
  diagLoading.value = true
  try {
    diagnostics.value = await api.sessionDiagnostics(props.id)
  } catch (e) {
    diagnostics.value = { summary: t('读取会话日志失败：') + e.message, logTail: [] }
  } finally {
    diagLoading.value = false
  }
}

// ---------------- 页面动作 ----------------

async function load() {
  clearAll()
  try {
    game.value = await api.getGame(props.id)
  } catch (e) {
    cardMessage.value = t('读取游戏信息失败：') + e.message
    view.value = 'error'
    return
  }
  // 租约不在这里申请：停在「未启动 / 已停止」页时并没有串流，占着租约会让
  // 另一台设备进同一个游戏的游玩页直接 409。申请点挪到真正要挂 iframe 之前
  // （见 startBoot 的 player 阶段），符合 MOBILE-PLAN §6.7「启动串流前获取」。
  await startBoot()
}

async function launch() {
  busy.value = true
  try {
    await api.startGame(props.id)
  } catch (e) {
    busy.value = false
    cardMessage.value = t('启动失败：') + e.message
    view.value = 'error'
    return
  }
  busy.value = false
  await startBoot(true)
}

async function restart() {
  busy.value = true
  try {
    try {
      await api.stopGame(props.id)
    } catch {
      // 已经停了
    }
    await api.startGame(props.id)
  } catch (e) {
    busy.value = false
    cardMessage.value = t('重新启动失败：') + e.message
    view.value = 'error'
    return
  }
  busy.value = false
  await startBoot(true)
}

/** 校准返回 restarted 时只重建 UI，不必再 stop/start 一次 */
async function rebootStream() {
  showFrame.value = false
  try {
    game.value = await api.getGame(props.id)
  } catch {
    // 读不到就用旧数据，startBoot 仍会按会话状态继续
  }
  await startBoot(autoCalibrateAllowed)
}

/** 自动校准：受全局开关控制，失败时静默，避免每次进游戏弹提示 */
async function maybeAutoCalibrate() {
  if (!canvasAutoCalibrate.value) return
  if (!autoCalibrateAllowed || autoCalibrateRunning || calibrating.value) return
  if (view.value !== 'playing' || pageGone) return
  autoCalibrateRunning = true
  autoCalibrating.value = true
  try {
    const r = await api.calibrateCanvas(props.id, false)
    if (pageGone) return
    if (r.status === 'restarted') {
      notify.info(t("正在按实际窗口校准画布：{0}×{1}", r.canvasWidth, r.canvasHeight))
      await rebootStream()
    } else if (r.status === 'failed') {
      notify.warning(r.message)
    }
  } catch {
    // 自动校准失败不打扰用户；需要时点右上角按钮重试
  } finally {
    autoCalibrateRunning = false
    autoCalibrating.value = false
  }
}

/** 手动校准：即使全局是「手动模式」也执行，并给出明确结果 */
async function calibrateManual() {
  if (calibrating.value || autoCalibrating.value || !playing.value) return
  calibrating.value = true
  try {
    const r = await api.calibrateCanvas(props.id, true)
    if (r.status === 'restarted') {
      notify.success(t("{0}，正在重新进入游戏", r.message))
      await rebootStream()
    } else if (r.status === 'ok') {
      notify.success(r.message)
    } else {
      notify.warning(r.message)
    }
  } catch (e) {
    notify.error(t("校准失败：{0}", e.message))
  } finally {
    calibrating.value = false
  }
}

/** 采集一帧遥测；iframe 未就绪时字段留空，不阻塞发送 */
function telemetryPayload(event, message = '') {
  const w = frame.value?.contentWindow
  const d = w?.document
  const v = d?.querySelector('video')
  return buildSample({
    event,
    gameId: props.id,
    message,
    heapBytes: performance.memory?.usedJSHeapSize,
    iframeHeapBytes: w?.performance?.memory?.usedJSHeapSize,
    decoded: v?.webkitDecodedFrameCount,
    dropped: v?.webkitDroppedFrameCount,
    videoW: v?.videoWidth,
    videoH: v?.videoHeight,
    videoTime: v?.currentTime,
    readyState: v?.readyState,
    visibility: document.visibilityState,
    viewport: `${window.innerWidth}x${window.innerHeight}`,
    canvas: `${game.value?.width || ''}x${game.value?.height || ''}`,
    window: winRect.value ? `${winRect.value.width}x${winRect.value.height}` : '',
    ua: navigator.userAgent,
  })
}

function sendTelemetry(event, message = '') {
  postTelemetry(telemetryPayload(event, message))
}

function startTelemetry() {
  stopTelemetry()
  sendTelemetry('playing_start')
  telemetryTimer = setInterval(() => sendTelemetry('sample'), TELEMETRY_MS)
}

function stopTelemetry() {
  if (telemetryTimer) clearInterval(telemetryTimer)
  telemetryTimer = null
}

/** 页面脚本错误：立即上报，带堆内存与解码状态 */
function onPageError(e) {
  const msg = e?.message || e?.reason?.message || String(e?.reason || e)
  sendTelemetry('pageerror', msg)
}

function primaryAction() {
  if (busy.value) return
  if (view.value === 'occupied' || view.value === 'denied') return retryLease()
  if (view.value === 'not-started') return launch()
  if (view.value === 'stopped' || view.value === 'crashed') return restart()
  if (view.value === 'error') return load()
}

function cancelBoot() {
  bootToken++
  clearBootTimers()
  stopPolling()
  stopHeartbeat()
  wakeLock.release()
  showFrame.value = false
  leave()
  router.push(`/game/${props.id}`)
}

/**
 * 关闭游戏。
 *
 * 关闭要等游戏自己存盘退出（10~15s），不能把用户锁在游玩页干等：
 * 先发起停止请求，然后立刻回到来源页面，进度由全局横幅展示
 * （见 closing.js / ClosingBanner），和「启动游戏」的体验一致。
 */
async function closeGame() {
  if (!canHeartbeat()) return
  beginClose(props.id, game.value?.name)
  // 不等待：请求照常走完，服务端会等游戏自己退出后再收拾串流
  api.stopGame(props.id).catch((e) => notify.error(t("关闭失败：{0}", e.message)))
  stopPolling()
  stopHeartbeat()
  wakeLock.release()
  leave()
  backToSource()
}

function stepDone(p) {
  return PHASES.indexOf(p) < PHASES.indexOf(phase.value)
}

// ---------------- 全屏 ----------------

/**
 * 全屏的是 stage，不是整个 play-wrap：
 * 浏览器只渲染全屏元素子树，顶栏作为兄弟节点自然不在画面内。
 * 进度覆盖层与错误卡片在 stage 内，全屏时照常可见。
 */
async function toggleFullscreen() {
  if (fullscreenActive.value) return exitFullscreen()
  return enterFullscreen()
}

/**
 * 进入全屏。返回是否真的拿到了全屏（或按平台退回了沉浸模式）。
 *
 * 返回布尔是因为移动端的自动全屏要靠它判断：浏览器拒绝时（没有用户手势）
 * 需要显示一个「横屏全屏」按钮，而不是静默失败让用户以为点了没反应。
 *
 * 移动端不退回沉浸模式：沉浸会连顶栏一起藏掉（全局 `.play-wrap.immersive
 * .play-bar{display:none}`），手机上既没有 Esc 也没有鼠标移入，等于没有出口。
 */
async function enterFullscreen() {
  const el = stage.value
  if (!el) return false
  needFullscreenGesture.value = false
  let ok = false
  try {
    if (el.requestFullscreen) {
      await el.requestFullscreen({ navigationUI: 'hide' })
      ok = true
    } else if (el.webkitRequestFullscreen) {
      el.webkitRequestFullscreen()
      ok = true
    } else {
      ok = fallbackImmersive()
    }
  } catch {
    ok = fallbackImmersive()
  }
  if (ok) lockLandscape()
  return ok
}

/** 拿不到 Fullscreen API 时的桌面回退；移动端返回 false 交给遮罩按钮 */
function fallbackImmersive() {
  if (isMobile.value) return false
  enterImmersive()
  return true
}

/** 从全屏遮罩进入：这是用户手势，成功率最高 */
async function fullscreenFromGesture() {
  const ok = await enterFullscreen()
  needFullscreenGesture.value = !ok
  if (ok) scheduleMobileBarHide()
}

async function exitFullscreen() {
  try {
    if (document.fullscreenElement) {
      await document.exitFullscreen()
    } else if (document.webkitFullscreenElement) {
      document.webkitExitFullscreen()
    }
  } catch {
    // 可能已被 Esc 退出，忽略
  }
  exitImmersive()
  unlockOrientation()
}

function enterImmersive() { isImmersive.value = true }
function exitImmersive() { isImmersive.value = false }

function onFullscreenChange() {
  const el = document.fullscreenElement || document.webkitFullscreenElement
  isFullscreen.value = !!el && el === stage.value
  if (isFullscreen.value) isImmersive.value = false
  // 全屏拿到后遮罩就不需要了；退出全屏也不重新弹——用户可能只是切换一下
  if (isFullscreen.value) needFullscreenGesture.value = false
  nextTick(fitStage)
}

/** 移动端全屏后尽量锁横屏；不支持（桌面/iOS）静默忽略 */
function lockLandscape() {
  try {
    screen.orientation?.lock?.('landscape')?.catch(() => {})
  } catch {
    // 不支持则忽略
  }
}

function unlockOrientation() {
  try {
    screen.orientation?.unlock?.()
  } catch {
    // 忽略
  }
}

function onKeydown(e) {
  if (e.altKey && e.key === 'Enter') {
    e.preventDefault()
    toggleFullscreen()
    return
  }
  // Fullscreen API 下 Esc 由浏览器原生处理；沉浸模式没有原生退出，需要自己接
  if (e.key === 'Escape' && isImmersive.value) exitFullscreen()
}

/** 虚拟键盘上的 Esc：沉浸模式没有浏览器原生的「按 Esc 退出」，这里补上 */
function onTouchpadEscape() {
  if (isImmersive.value) exitFullscreen()
}

/**
 * 长按菜单：移动端 stage 内一律拦掉（长按弹出「保存图片/复制」会中断操作），
 * 桌面端保持浏览器默认，不改既有行为。
 */
function onStageContextMenu(e) {
  if (isMobile.value) e.preventDefault()
}

// ---------------- 生命周期 ----------------

function clearAll() {
  bootToken++
  clearBootTimers()
  stopPolling()
  stopHeartbeat()
  stopLeaseTimer()
  clearTimeout(streamFitTimer)
  streamFitTimer = null
  clearTimeout(autoCalibrateTimer)
  autoCalibrateTimer = null
  clearTimeout(mobileBarTimer)
  mobileBarTimer = null
  clearWindowSamples()
  stopTelemetry()
  autoCalibrateAllowed = false
  showFrame.value = false
  confirmClose.value = false
  needFullscreenGesture.value = false
  mobileMenuOpen.value = false
  cursorObserver?.disconnect()
  cursorObserver = null
  unwatchInnerFullscreen()
  unwatchInnerTap()
  unwatchTopGuard()
}

/**
 * 画面按游戏主窗口裁剪黑边：容器铺满 stage，内部画布放大并位移，
 * 把窗口外的黑边推出容器外裁掉（见 `play-crop.js`）。
 *
 * 历史上按窗口裁剪失败过两次：
 *   - 改 iframe 布局尺寸：Selkies 在 attach 时记下几何，之后不刷新，
 *     实测指针整体偏 +140 画布像素；
 *   - 用 transform 缩放 iframe：浏览器给 iframe 内部的事件坐标不除以缩放比，
 *     指针被放大 1.48 倍，越往右下偏得越多（实测注入点被钳到屏幕右下角）。
 * 所以这次只改 iframe **内部**的 `.video-container` 与其中的 video/canvas。
 *
 * 关于 iframe 的位置：`manual_resolution` 为 true 时 Selkies 走 sink 路径
 * （`_applySinkCoordinates` = `(clientY - boxTop) * sinkH / boxH`，boxTop 是
 * 元素在页面上的绝对坐标），iframe 与容器一起移动时映射自动成立——已实测
 * 容器下移 44px 后落点仍然准确。只有 `_windowMath` 兜底路径才会因 iframe
 * 离开 (0,0) 而整体偏移，manual 模式下走不到那条路。
 *
 * 窗口矩形为 null（游戏未运行 / xwininfo 失败）时自动退回按画布比例铺满。
 */
let stageObserver = null
let streamFitTimer = null
let windowSampleTimers = []
let windowSampleToken = 0

/**
 * 画面顶部与 stage 上沿的间距（iframe 内部的额外留白）。
 *
 * stage 之上就是顶栏；画面若紧贴上沿，指针停在那一条会落在游戏窗口的上沿
 * （实测画布 y=12，正是 Wine 窗口的边框/菜单区），Kirikiri 会因此弹出窗口
 * 菜单，画面闪一下。留一条空隙，指针在离开画面前就离开游戏窗口。
 *
 * 空隙只是缓冲，真正挡住窗口上沿的是容器顶部的输入屏蔽带（`TOP_GUARD_PX`，
 * 见 `play-crop.js`）：空隙本身不接收事件，指针再往下一点就进了容器顶行。
 */
const INNER_TOP_GAP = 8

/**
 * 按采样表跟随窗口尺寸，直到稳定。
 *
 * run-game.sh 在启动后 4–10 秒才把过小的窗口放大，进入播放时读到的矩形
 * 可能是放大前的。这里先立即取一次（进画面马上就能裁剪），再按
 * WINDOW_SAMPLE_DELAYS 补采：尺寸变化就重算裁剪；连续两次相同且已跨过
 * 8s 采样点即认为稳定，清掉剩余采样。最多 5 次请求，不会长期轮询。
 */
function refreshWindowRect() {
  clearWindowSamples()
  const token = windowSampleToken
  let last = null

  /** @param {number} at 本次采样相对进入播放的毫秒数 */
  const sample = async (at) => {
    if (token !== windowSampleToken || view.value !== 'playing') {
      clearWindowSamples()
      return
    }
    const rect = await api.gameWindow(props.id)
    // 等待请求期间可能已经离开播放 / 开始新一轮采样：丢弃这次结果
    if (token !== windowSampleToken || view.value !== 'playing') {
      clearWindowSamples()
      return
    }
    // 两次都取不到窗口（xwininfo 失败 / 尚未找到）不算稳定，继续按表补采
    if (rect && sameWindowRect(rect, last)) {
      // 不能一相同就停：放大前窗口本身是稳定的，1.5s 就停会拿到放大前的
      // 旧矩形。至少跨过 8s 采样点，覆盖 run-game.sh 的放大窗口期。
      if (at >= WINDOW_STABLE_AFTER_MS) clearWindowSamples()
      return
    }
    last = rect
    winRect.value = rect
    nextTick(fitStage)
  }

  windowSampleTimers = WINDOW_SAMPLE_DELAYS.map((ms) => setTimeout(() => sample(ms), ms))
  // 立即取一次，进入画面时就能按当前窗口裁剪，不必等到第一次补采
  sample(0)
}

function clearWindowSamples() {
  windowSampleToken++
  for (const id of windowSampleTimers) clearTimeout(id)
  windowSampleTimers = []
}

/**
 * iframe 内部的顶部留白。
 *
 * 移动端顶栏是浮层（不占布局，隐藏后整块 stage 都是画面），所以裁剪必须
 * 在 iframe 内部把顶栏高度让出来，否则画面顶端会被顶栏压住。
 *
 * 顶栏显隐时**不**重算裁剪：游戏里每次点按都会显隐顶栏，跟着重排画面会让
 * 画面每点一下就跳一次，还会触发 Selkies 反复重算几何。所以留白按「顶栏
 * 存在的高度」固定，顶栏隐藏时那一条显示为画布底色。
 * 全屏/沉浸时顶栏不在渲染树里，留白归 0。桌面端顶栏占布局，stage 本来就在
 * 它下面，同样返回 0。
 */
function topInset() {
  if (!isMobile.value) return 0
  if (fullscreenActive.value) return 0
  return topbarH.value
}

function fitStage() {
  const el = stage.value
  const f = frame.value
  if (!el || !f) return
  const rect = el.getBoundingClientRect()

  // iframe 必须铺满 stage：Selkies 的指针换算按元素绝对矩形算，iframe 与
  // stage 一起移动没问题，但尺寸对不上会让映射比例失真。
  //
  // 例外一：Selkies 自己界面里的全屏会把 iframe 元素本身变成全屏元素，尺寸由
  // 浏览器的 `:fullscreen` 样式接管。这时再用 stage 的矩形写死 px 会跟浏览器
  // 抢尺寸，画面在两种尺寸之间反复跳动。
  // 例外二：iframe 全屏时 stage 整个不在渲染树里，矩形是 0——这时候不能提前
  // 返回，裁剪要按 iframe 自己的内部视口重算（见 `centerStream`）。
  const fsEl = document.fullscreenElement || document.webkitFullscreenElement
  if (rect.width && rect.height && (!fsEl || fsEl === el)) {
    f.style.width = `${Math.floor(rect.width)}px`
    f.style.height = `${Math.floor(rect.height)}px`
  }
  centerStream(f)
}

/**
 * iframe 内部的视口尺寸。
 *
 * 不能用 `f.clientWidth`：Selkies 自己界面里的「全屏」走的是 iframe 内部
 * 的 Fullscreen API，被全屏的是 iframe 里的 `documentElement`，外层 iframe
 * 元素的 CSS 尺寸由 UA 样式 `:fullscreen { width/height: 100% }` 接管，我们
 * 写死的 px 值会被压掉。读内部视口才拿得到真实可用区域。
 */
function innerBox(f) {
  const doc = f.contentDocument
  const de = doc?.documentElement
  const w = de?.clientWidth || f.clientWidth
  const h = de?.clientHeight || f.clientHeight
  return { width: w, height: h }
}

/**
 * 在 iframe 内部按游戏主窗口裁剪黑边并居中。
 *
 * 画面居中不能靠移动 iframe（见上），只能改 iframe 内部的容器：容器缩到
 * 窗口比例并居中，内部 video/canvas 放大后按窗口位置位移，超出容器的黑边
 * 由容器的 overflow:hidden 裁掉。Selkies 的指针换算是按「元素矩形」算的
 * （`getBoundingClientRect` + 居中留白修正），所以容器居中后映射依旧正确。
 */
function centerStream(f) {
  const doc = f.contentDocument
  if (!doc) return
  // stage 已经从顶栏下方开始（顶栏不再是浮层），整块都能用；
  // 只留一点上边距，避免画面最顶端贴着顶栏下沿——那一条正好对应游戏窗口
  // 的上沿（实测画布 y=12，正是 Wine 窗口边框），指针停在那里会触发
  // Kirikiri 的窗口菜单，画面闪一下。
  //
  // 移动端顶栏是浮层：顶栏可见时按它的高度让出位置，隐藏/全屏时让 0，
  // 让画面用满整屏。桌面端 topInset() 恒为 0，行为与原来一致。
  const inset = topInset()
  const full = innerBox(f)
  // box 是「扣掉顶部留白之后」的可用区域；再把同一数值作为 topBar 传给裁剪，
  // 容器才不会越过 iframe 下沿（桌面 inset=0，与原来完全一致）。
  const topPad = INNER_TOP_GAP + inset
  const box = {
    width: full.width,
    height: Math.max(1, full.height - topPad),
  }
  const canvas = {
    width: Number(game.value?.width) || 1280,
    height: Number(game.value?.height) || 720,
  }
  if (!box.width || !box.height) return
  let style = doc.getElementById('moeshelf-stream-fit')
  if (!style) {
    style = doc.createElement('style')
    style.id = 'moeshelf-stream-fit'
    doc.head.appendChild(style)
  }
  style.textContent = streamFitStyle(box, canvas, winRect.value, topPad)
  topGuard.value = topGuardRect(box, canvas, winRect.value, topPad)
  // Selkies 的窗口几何只在 resize 时重算；容器改尺寸后要让它重新量一次
  clearTimeout(streamFitTimer)
  streamFitTimer = setTimeout(() => {
    try {
      f.contentWindow?.dispatchEvent(new Event('resize'))
    } catch {
      // 跨域或 iframe 已卸载：忽略
    }
  }, 80)
}

/**
 * 顶部悬停屏蔽。
 *
 * 裁剪后容器最上面那一行就是游戏窗口的上沿（画布 y=12）。指针停在上面会被
 * Kirikiri 当成「移到窗口顶部」，弹出窗口菜单并重绘一次画面——用户看到的是
 * 「鼠标到顶部画面就抖」。只靠容器上方那 8px 空隙不够：空隙在容器之外、
 * 不接收事件，指针再往下 1px 就进了容器顶行。
 *
 * 这里在 iframe 内部按捕获阶段把屏蔽带里的**悬停移动**拦掉（含
 * `pointerrawupdate`，Selkies 用高精度指针事件发坐标）：游戏收不到那里的
 * 坐标，菜单就不会自己弹出来。按下与抬起照常转发——用户真想点游戏自己的
 * 菜单栏时仍然点得到，拖拽划进顶部也不会把鼠标键卡住。画面一个像素都不裁。
 *
 * 只拦画面本身：Selkies 的侧边栏、工具栏也覆盖在 y=0 附近，它们的按钮
 * （侧边栏头部在 y=18..63）必须照常可点，所以事件目标不在 `.video-container`
 * 里时一律放行。
 */
const topGuard = ref({ top: 0, bottom: 0 })
let guardHandler = null
let guardWindow = null

const GUARD_EVENTS = ['pointerrawupdate', 'pointermove', 'mousemove']

function watchTopGuard() {
  const w = frame.value?.contentWindow
  if (!w) return
  unwatchTopGuard()
  guardHandler = (e) => {
    const { top, bottom } = topGuard.value
    if (!bottom) return
    // 侧边栏 / 工具栏的按钮：不在画面容器里，不归屏蔽带管
    const target = e.target
    if (!target?.closest?.('.video-container')) return
    if (e.clientY >= top && e.clientY < bottom) e.stopImmediatePropagation()
  }
  try {
    for (const name of GUARD_EVENTS) {
      w.addEventListener(name, guardHandler, { capture: true, passive: true })
    }
    guardWindow = w
  } catch {
    // 跨域：忽略
  }
}

function unwatchTopGuard() {
  if (!guardHandler || !guardWindow) return
  try {
    for (const name of GUARD_EVENTS) {
      guardWindow.removeEventListener(name, guardHandler, { capture: true })
    }
  } catch {
    // 已卸载：忽略
  }
  guardHandler = null
  guardWindow = null
}

function onVisibility() {
  if (document.visibilityState === 'visible') {
    if (view.value === 'playing') {
      pollSession()
      // 切回前台：系统在隐藏时释放了 Wake Lock，必须重新申请（仅移动端）
      if (isMobile.value) wakeLock.onVisibility('visible')
    }
    if (leaseState.value === 'held') {
      // 隐藏期间续租定时器是停的；回来先恢复定时器并立刻续一次，
      // 若已被别的设备接管（409），refreshLease 会转成占用卡。
      startLeaseTimer()
      refreshLease()
    }
  } else if (document.visibilityState === 'hidden') {
    if (view.value === 'playing') sendTelemetry('hidden')
    // 隐藏时停止续租：让 90 秒 TTL 自然过期，另一台设备才能接管
    stopLeaseTimer()
  }
  updatePresence()
}

// 会话诊断的摘要由后端按请求语言翻译，切语言后重取
const stopLocaleWatch = onLocaleChange(() => {
  if (diagnostics.value) loadDiagnostics()
})

/** pagehide 是卸载路径上唯一还能发 keepalive 请求的时机；leave 已有心跳兜底 */
function onPageHide() {
  releaseLease()
  leave()
}

/**
 * 从 bfcache 返回：pagehide 里已经把租约释放了，但 iframe 还在，
 * 回来必须立刻重新申请，否则接下来的串流请求会全部 403。
 */
function onPageShow(e) {
  if (!e.persisted) return
  if (view.value !== 'playing' && view.value !== 'booting') return
  acquireLease().then((r) => {
    if (r === 'conflict' || r === 'denied') view.value = blockedView(r)
  })
}

onMounted(() => {
  // 虚拟按键开关是用户自己的选择，跨会话保留
  touchpadOn.value = readTouchpadEnabled(defaultLocalStorage())
  // 首屏就离线时浏览器不一定再补发 offline 事件，这里先读一次（仅移动端提示）
  offline.value = isMobile.value && typeof navigator !== 'undefined' && navigator.onLine === false
  window.addEventListener('error', onPageError)
  window.addEventListener('unhandledrejection', onPageError)
  load()
  if (stage.value) {
    stageObserver = new ResizeObserver(fitStage)
    stageObserver.observe(stage.value)
  }
  nextTick(fitStage)
  nextTick(measureTopbar)
  window.addEventListener('resize', onWindowResize)
  window.addEventListener('orientationchange', onWindowResize)
  document.addEventListener('visibilitychange', onVisibility)
  document.addEventListener('fullscreenchange', onFullscreenChange)
  document.addEventListener('webkitfullscreenchange', onFullscreenChange)
  window.addEventListener('keydown', onKeydown)
  window.addEventListener('pagehide', onPageHide)
  window.addEventListener('pageshow', onPageShow)
  window.addEventListener('offline', onOffline)
  window.addEventListener('online', onOnline)
  if (isMobile.value) scheduleMobileBarHide()
})

onBeforeUnmount(() => {
  stopLocaleWatch()
  stopMaintenanceWatch()
  clearTimeout(maintenanceTimer)
  sendTelemetry('unload')
  pageGone = true
  window.removeEventListener('error', onPageError)
  window.removeEventListener('unhandledrejection', onPageError)
  stageObserver?.disconnect()
  stageObserver = null
  document.removeEventListener('visibilitychange', onVisibility)
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  document.removeEventListener('webkitfullscreenchange', onFullscreenChange)
  window.removeEventListener('resize', onWindowResize)
  window.removeEventListener('orientationchange', onWindowResize)
  window.removeEventListener('keydown', onKeydown)
  window.removeEventListener('pagehide', onPageHide)
  window.removeEventListener('pageshow', onPageShow)
  window.removeEventListener('offline', onOffline)
  window.removeEventListener('online', onOnline)
  clearTimeout(mobileBarTimer)
  wakeLock.dispose()
  if (document.fullscreenElement) document.exitFullscreen?.().catch(() => {})
  if (document.webkitFullscreenElement) document.webkitExitFullscreen?.()
  unlockOrientation()
  clearAll()
  releaseLease()
  leave()
})
</script>

<template>
  <div
    class="play-wrap"
    :class="{ immersive: isImmersive, 'play-mobile': isMobile }"
    ref="wrapEl"
    @mousemove="showBar = true"
  >
    <!-- 桌面顶栏：布局与行为保持原样，全部新逻辑都走 isMobile 分支 -->
    <div v-if="!isMobile" class="play-bar" :class="{ dim: !showBar }" @mouseleave="showBar = false">
      <button class="ghost-btn" @click="backToSource">{{ back.label }}</button>
      <span class="title">{{ game?.name || id }}</span>
      <span class="play-state" :class="stateTone">{{ stateText }}</span>
      <span class="title">{{ t("累计 {0}", formatPlaytime(playedSeconds)) }}</span>
      <span
        v-if="playing && latency != null"
        class="play-latency"
        :class="latencyTone(latency)"
      >{{ t("时延 {0} ms", latency) }}</span>
      <div class="spacer" />
      <button
        v-if="playing"
        class="ghost-btn"
        :disabled="calibrating || autoCalibrating"
        @click="calibrateManual"
      >{{ calibrating || autoCalibrating ? t('校准中…') : t('校准分辨率') }}</button>
      <button
        v-if="view === 'playing' || view === 'booting'"
        class="ghost-btn danger"
        @click="closeGame"
      >{{ t("关闭游戏") }}</button>
      <button class="ghost-btn" @click="router.push(`/game/${id}`)">{{ t("会话管理") }}</button>
      <button class="ghost-btn" @click="toggleFullscreen">
        {{ fullscreenActive ? t('⤢ 退出全屏') : t('⛶ 全屏') }}
      </button>
    </div>

    <!--
      移动顶栏放在 stage 内：全屏的是 stage，顶栏作为它的子节点在全屏时
      依然可见（这也是关闭确认、提示层要放进 stage 的原因）。
      浮层而不占布局——隐藏后画面要用满整屏（`topInset` 让画面从它下方开始）。
      高度由 `--play-topbar-h` 提供，`play-crop.js` 只认这个变量。
    -->
    <div
      ref="stage"
      class="play-stage"
      @contextmenu="onStageContextMenu"
      @pointerdown="onStagePointerDown"
    >
      <div
        v-if="isMobile"
        ref="mobileBarEl"
        class="play-bar play-bar-mobile"
        :class="{ 'is-hidden': !mobileBarVisible }"
        @click.self="toggleMobileBar"
      >
        <button class="ghost-btn play-mobile-back" :aria-label="back.label" @click.stop="backToSource">←</button>
        <span class="title play-mobile-title">{{ topTitle }}</span>
        <span class="play-state" :class="stateTone">{{ stateText }}</span>
        <div class="spacer" />
        <button
          class="ghost-btn"
          :aria-expanded="mobileMenuOpen"
          @click.stop="mobileMenuOpen = !mobileMenuOpen; scheduleMobileBarHide()"
        >{{ t("更多") }}</button>

        <div v-if="mobileMenuOpen" class="play-more-menu">
          <button
            v-if="playing"
            class="btn"
            :disabled="calibrating || autoCalibrating"
            @click.stop="closeMobileMenu(); calibrateManual()"
          >{{ calibrating || autoCalibrating ? t('校准中…') : t('校准分辨率') }}</button>
          <button class="btn" @click.stop="closeMobileMenu(); router.push(`/game/${id}`)">
            {{ t("会话管理") }}
          </button>
          <button class="btn" @click.stop="mobileFullscreen">
            {{ fullscreenActive ? t('⤢ 退出全屏') : t('⛶ 全屏') }}
          </button>
          <button class="btn" :aria-pressed="touchpadOn" @click.stop="toggleTouchpad">
            {{ touchpadOn ? t('虚拟按键：开') : t('虚拟按键：关') }}
          </button>
          <p class="play-more-hint">{{ t("虚拟按键发送的是按键事件，不支持中文输入法。") }}</p>
          <button
            v-if="view === 'playing' || view === 'booting'"
            class="btn danger"
            @click.stop="requestClose"
          >{{ t("关闭游戏") }}</button>
        </div>
      </div>

      <!--
        顶栏隐藏后，画面上方留一条透明条用来把顶栏叫回来。
        iframe 会吞掉所有点击，父页面收不到，所以只能用这条覆盖层：
        高度只占顶栏那一块，而那块在裁剪里本来就是空隙 + 输入屏蔽带。
      -->
      <div
        v-if="isMobile && !mobileBarVisible && !fullscreenActive"
        class="play-tap-strip"
        :style="{ height: topbarH + 'px' }"
        @click="showMobileBar"
      />

      <div v-if="showFrame" ref="viewport" class="play-viewport">
        <iframe
          :key="frameKey"
          ref="frame"
          :src="streamUrl"
          class="play-frame"
          allow="autoplay; fullscreen; microphone; clipboard-read; clipboard-write"
          allowfullscreen
          @load="onFrameLoad"
        />
      </div>

      <!-- 虚拟按键：默认关闭，用户在「更多」里打开后才出现 -->
      <TouchPad
        v-if="isMobile && touchpadOn && playing"
        :frame="frame"
        @escape="onTouchpadEscape"
      />

      <!-- 自动全屏被拒（没有用户手势）：给一个按钮，点击后才真正进全屏。
           只在顶栏可见时提示，顶栏自动隐藏后不再挡画面（仍可从「更多」进入）。 -->
      <div
        v-if="isMobile && needFullscreenGesture && !fullscreenActive && mobileBarVisible && !card && view !== 'booting'"
        class="play-fs-prompt"
      >
        <button class="btn primary sm" @click="fullscreenFromGesture">{{ t("横屏全屏") }}</button>
      </div>

      <!-- 维护提示：全局遮罩在全屏时不可见，这里在 stage 内补一条 -->
      <div v-if="isMobile && maintenanceHint" class="play-maintenance">
        {{ t("门户正在更新维护，恢复后画面会自动重连。") }}
      </div>

      <!-- 断网：重新连接（重新取租约 + 重载 iframe）。
           必须压过状态卡：断网时状态卡（未启动/占用/崩溃）会同时存在，
           同 z-index 时后渲染的状态卡把「重新连接」按钮盖住，用户无法恢复。 -->
      <div v-if="isMobile && offline" class="play-overlay play-overlay-top">
        <div class="play-card tone-error">
          <div class="play-card-icon">!</div>
          <h1>{{ t("网络已断开") }}</h1>
          <p class="play-card-desc">{{ t("检查网络后重新连接。重新连接会重新申请观看权限并重载画面。") }}</p>
          <div class="play-card-actions">
            <button class="btn primary sm" @click="reconnect">{{ t("重新连接") }}</button>
          </div>
        </div>
      </div>

      <!-- 关闭确认：只有移动端需要（桌面保持原来的一键关闭） -->
      <div v-if="isMobile && confirmClose" class="play-overlay">
        <div class="play-card tone-error">
          <div class="play-card-icon">?</div>
          <h1>{{ t("关闭游戏？") }}</h1>
          <p class="play-card-desc">{{ t("关闭会结束当前会话，游戏会先尝试存盘再退出。") }}</p>
          <div class="play-card-actions">
            <button class="btn" @click="confirmClose = false">{{ t("取消") }}</button>
            <button class="btn primary sm" @click="confirmCloseNow">{{ t("关闭游戏") }}</button>
          </div>
        </div>
      </div>

      <!-- 必须放在 stage 内：全屏时 stage 之外的内容不渲染 -->
      <button
        v-if="fullscreenActive"
        class="play-fs-exit"
        :title="t('退出全屏（Esc）')"
        @click="exitFullscreen"
      >{{ t("⤢ 退出全屏") }}</button>

      <transition name="play-fade">
        <div v-if="view === 'booting'" class="play-overlay">
          <div class="play-boot-card">
            <div class="play-boot-ring" :style="{ '--p': percent + '%' }">
              <span class="play-boot-percent">{{ percent }}<em>%</em></span>
            </div>
            <div class="play-boot-stage">{{ phaseLabel(phase) }}</div>
            <div class="play-boot-track">
              <span class="play-boot-fill" :style="{ width: percent + '%' }" />
            </div>
            <ol class="play-boot-steps">
              <li
                v-for="p in PHASES"
                :key="p"
                :class="{ done: stepDone(p), on: p === phase }"
              >{{ phaseLabel(p) }}</li>
            </ol>
            <button class="link-btn" @click="cancelBoot">{{ t("取消并返回详情") }}</button>
          </div>
        </div>
      </transition>

      <div v-if="card" class="play-overlay">
        <div class="play-card" :class="`tone-${card.tone}`">
          <div class="play-card-icon">{{ card.icon }}</div>
          <h1>{{ card.title }}</h1>
          <p class="play-card-desc">{{ cardDesc }}</p>

          <div v-if="diagLoading" class="play-diag-loading">{{ t("正在读取游戏日志…") }}</div>

          <div v-if="diagnostics?.summary" class="play-diag">
            <div class="play-diag-line">{{ diagnostics.summary }}</div>
            <dl
              v-if="diagnostics.exitCode != null || diagnostics.signal"
              class="play-diag-facts"
            >
              <div v-if="diagnostics.exitCode != null">
                <dt>{{ t("退出码") }}</dt><dd>{{ diagnostics.exitCode }}</dd>
              </div>
              <div v-if="diagnostics.signal">
                <dt>{{ t("终止信号") }}</dt><dd>{{ diagnostics.signal }}</dd>
              </div>
            </dl>
          </div>

          <pre v-if="diagnostics?.logTail?.length" class="play-log">{{ diagnostics.logTail.join('\n') }}</pre>

          <div class="play-card-actions">
            <button class="btn primary sm" :disabled="busy" @click="primaryAction">
              {{ card.primary }}
            </button>
            <button class="btn" @click="backToSource">{{ back.label }}</button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
/*
 * 游玩页移动端样式。
 *
 * 只放移动端形态（由 .play-mobile 限定），桌面端规则仍留在全局 styles.css，
 * 这样桌面端连一条新规则都不会命中。颜色全部用既有主题变量。
 */

/*
 * 顶栏高度变量：桌面 44px 与 styles.css 的 .play-bar 一致，移动端抬到 56px
 * （放得下返回、标题、状态、更多四个元素并留出安全区）。
 * JS 侧（topbarH / centerStream）读的是它，改高度只改这里。
 */
.play-wrap {
  --play-topbar-h: 44px;
}

.play-wrap.play-mobile {
  --play-topbar-h: 56px;
}

.play-mobile .play-bar-mobile {
  /* 高度来自 --play-topbar-h（PlayView 的 topbarH），与 play-crop.js 同源 */
  height: calc(var(--play-topbar-h) + env(safe-area-inset-top));
  padding-top: env(safe-area-inset-top);
  padding-left: calc(10px + env(safe-area-inset-left));
  padding-right: calc(10px + env(safe-area-inset-right));
  gap: 8px;
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  /* 压在提示层之上：加载失败/占用卡出现时顶栏仍要能返回，也不能被
     遮罩的 backdrop-filter 糊掉 */
  z-index: 10;
  transition: opacity .2s, transform .2s;
}

.play-mobile .play-bar-mobile.is-hidden {
  opacity: 0;
  transform: translateY(-100%);
  pointer-events: none;
}

/* 顶栏里的「←」与「更多」也是触控目标，按 40px 抬（基础高度 28px） */
.play-mobile .play-bar-mobile .ghost-btn {
  height: var(--ctl-h-lg);
}

.play-mobile .play-mobile-back {
  /* 只放箭头：返回文案带来源（「← 全部游戏」）在窄屏会挤掉游戏名，
     完整语义放进 aria-label 给读屏 */
  width: 34px;
  padding: 0;
  flex: none;
}

.play-mobile .play-mobile-title {
  min-width: 0;
  max-width: 38vw;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.play-mobile .play-more-menu {
  position: absolute;
  top: calc(100% + 6px);
  right: calc(10px + env(safe-area-inset-right));
  z-index: 7;
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: min(260px, calc(100vw - 28px));
  padding: 10px;
  border: 1px solid var(--media-line);
  border-radius: var(--radius);
  background: var(--media-glass-strong);
  box-shadow: var(--shadow);
}

/* 菜单里的按钮统一走 .btn 的 md 档；不抬高到 lg，否则一行放不下。
   底色/文字跟随顶栏的深色玻璃，不能用浅色主题的 .btn 默认色（会白字白底）。 */
.play-mobile .play-more-menu .btn {
  height: var(--ctl-h-md);
  justify-content: center;
  background: var(--media-overlay-btn);
  border-color: var(--media-line);
  color: var(--media-ink-strong);
}

.play-mobile .play-more-menu .btn:hover {
  background: var(--media-overlay-btn-hover);
}

.play-mobile .play-more-menu .btn.danger {
  color: var(--media-err);
  border-color: color-mix(in srgb, var(--media-err) 40%, transparent);
}

.play-mobile .play-more-hint {
  margin: 0;
  color: var(--media-ink);
  font-size: 11.5px;
  line-height: 1.5;
}

.play-mobile .play-tap-strip {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  z-index: 5;
  /* 透明但不吞掉布局：只用来接收「点一下叫回顶栏」 */
  background: transparent;
}

/* 卡片/确认层要压过虚拟按键（z-index 5），否则按键条会挡住按钮 */
.play-mobile .play-overlay {
  z-index: 8;
}

/* 断网层要压过状态卡（同为 8，后渲染的会赢），否则「重新连接」点不到 */
.play-mobile .play-overlay-top {
  z-index: 10;
}

.play-mobile .play-fs-exit {
  z-index: 11;
  /* 让到顶栏下方：全屏时它与「更多」按钮重叠 51px，点更多会直接退出全屏 */
  top: calc(var(--play-topbar-h) + env(safe-area-inset-top) + 8px);
  right: calc(12px + env(safe-area-inset-right));
  /* 基础高度是 28px，全屏下是唯一可见的退出控件，按 40px 触控目标抬 */
  height: var(--ctl-h-lg);
}

.play-mobile .play-fs-prompt {
  position: absolute;
  top: calc(var(--play-topbar-h) + env(safe-area-inset-top) + 10px);
  right: calc(10px + env(safe-area-inset-right));
  z-index: 5;
}

/* 维护提示：压在 stage 顶部中间，全屏时也随 stage 一起渲染 */
.play-mobile .play-maintenance {
  position: absolute;
  top: calc(var(--play-topbar-h) + env(safe-area-inset-top) + 10px);
  left: 50%;
  transform: translateX(-50%);
  z-index: 5;
  max-width: calc(100vw - 28px);
  padding: 8px 12px;
  border: 1px solid var(--media-overlay-line);
  border-radius: 999px;
  background: var(--media-overlay-btn);
  color: var(--media-ink-strong);
  font-size: 12px;
  text-align: center;
}

/*
 * 只在 stage 内禁掉触摸浏览器的默认手势：
 * - touch-action: manipulation 去掉双击缩放与 300ms 点击延迟；
 * - overscroll-behavior: none 阻止下拉刷新/边缘回弹把页面带走。
 * 全局的同类规则在 styles.css 的移动端基座里，这里只补 stage 这一块，
 * 避免影响其它页面。
 */
.play-mobile .play-stage {
  touch-action: manipulation;
  overscroll-behavior: none;
  -webkit-user-select: none;
  user-select: none;
  /* 顶栏是 stage 内的浮层：stage 从 y=0 开始，画面由 topInset 在 iframe
     内部让出顶栏高度，stage 自己不加 padding（否则 iframe 矩形会缩水，
     Selkies 的指针换算比例跟着变） */
}
</style>
