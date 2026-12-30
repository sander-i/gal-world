<!--
  SPDX-License-Identifier: MIT
  Copyright (c) 2026 sander
-->

<script setup>
import { t } from '../i18n.js'
import { auth } from '../auth.js'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { activateSkeleton } from '../skeleton-fx.js'
import { api } from '../api'
import { confirmAction, notify } from '../feedback'
import { formatPlaytime } from '../format'
import { backTarget } from '../list-origin'
import { playLink } from '../play-origin'
import { useGameLaunch } from '../use-game-launch'
import { useLatency } from '../use-latency'
import { useSessionRefresh } from '../use-session-refresh'
import { companyEnabled, localizationEnabled, loadSettings } from '../feature-flags'
import { isPhoneLayout } from '../mobile.js'
import { latencyTone } from '../latency'
import MediaRotator from '../components/MediaRotator.vue'
import MediaLightbox from '../components/MediaLightbox.vue'
import SaveDirPicker from '../components/SaveDirPicker.vue'
import SkeletonBlock from '../components/SkeletonBlock.vue'

const props = defineProps({ id: { type: String, required: true } })
const router = useRouter()
const route = useRoute()

/**
 * 返回按钮的目标由 URL 的 ?from= 决定：
 * 从列表页进来回列表并还原筛选，从首页或直接访问则回首页。
 * 用计算属性是因为用户可能在同一页面内切换游戏（详情页之间跳转）。
 */
const back = computed(() => backTarget(route))

const game = ref(null)
/** 只表示 getGame 是否回来：标题区骨架与整页错误都看它 */
const gameLoading = ref(true)
const error = ref('')

const saves = ref({ saveDirs: [], saveDirNames: [], current: '', original: '', backups: [] })
/**
 * 存档面板是否还在等 listSaves。
 *
 * 详情页的其余内容不等存档：游戏数据一到就整页渲染，存档面板单独占位。
 * 否则会先闪一次「暂无存档备份」再跳成列表。
 */
const savesLoading = ref(true)

/**
 * 合并存档面板状态。
 *
 * 后端写接口理应返回完整状态，但任何一处漏字段都会让模板读 undefined.length
 * 直接崩掉整页（表现为白屏）。这里以现有值为底，只覆盖响应里真实存在的键。
 */
function mergeSaves(res) {
  const base = saves.value || {}
  return {
    saveDirs: Array.isArray(res?.saveDirs) ? res.saveDirs : (base.saveDirs || []),
    saveDirNames: Array.isArray(res?.saveDirNames) ? res.saveDirNames : (base.saveDirNames || []),
    current: typeof res?.current === 'string' ? res.current : (base.current || ''),
    original: typeof res?.original === 'string' ? res.original : (base.original || ''),
    backups: Array.isArray(res?.backups) ? res.backups : (base.backups || []),
  }
}
/** 存档面板默认收起：没有备份时它只是一块占位，把详情页撑得很长 */
const savesOpen = ref(false)
/** 手动选择存档目录的弹窗 */
const dirPickerVisible = ref(false)
watch(() => saves.value.backups?.length, (n) => {
  if (n > 0) savesOpen.value = true
}, { immediate: true })
const saveLabel = ref('')
const saveDescription = ref('')
const savesBusy = ref(false)
/** 行内编辑：正在改标签/描述的备份名 */
const editingName = ref('')
const editLabel = ref('')
const editDescription = ref('')

/** 当前正在游玩的那份备份；未切换过则为 null */
const currentBackup = computed(() => {
  const name = saves.value?.current
  if (!name) return null
  return (saves.value.backups || []).find((b) => b.name === name) || null
})

/** 存档类型文案：computed 而非常量，否则语言切换后不更新 */
const saveKindText = computed(() => ({ MANUAL: t('手动'), ORIGINAL: t('原始'), PRE_RESTORE: t('自动快照') }))

/** 打包下载任务：两段式，先打包再下载 */
const downloadJob = ref(null)
const downloadBusy = ref(false)
/** 打包前预估：本地文件大小与预计耗时 */
const packageEstimate = ref(null)
let downloadTimer = null
const downloadPercent = computed(() => {
  const j = downloadJob.value
  if (!j || !j.totalBytes) return 0
  return Math.min(100, Math.round((j.doneBytes / j.totalBytes) * 100))
})
/** 打包已用时长与预估剩余（后端按实测吞吐推算，每秒刷新一次由轮询驱动） */
const downloadTiming = computed(() => {
  const j = downloadJob.value
  if (!j) return null
  return { elapsed: j.elapsedSeconds || 0, remaining: j.remainingSeconds || 0 }
})
const playtime = ref(null)
const cgSound = ref(false)
const switchMode = ref('page')
const rotationEnabled = ref(true)
/** 详情页大屏展示偏好：cg=优先 CG，cover=只看封面。游戏级选择优先，未选择时跟随全局 */
const mediaMode = ref('cg')
/**
 * mediaMode 的兜底时序标记。
 *
 * 并行加载后 getGame 与 settings 的到达顺序不确定：
 * - mediaModeFromGame：游戏自身配了 cover/cg，谁后到都不该被全局默认覆盖；
 * - mediaModePinned：用户手动点过切换，设置晚到也不能把选择冲掉。
 */
let mediaModeFromGame = false
let mediaModePinned = false
/** CG 层是否已就绪（首个图片 onload / 首个视频 canplay） */
const cgReady = ref(false)
/** 用户手动点了 CG：即使还没就绪也先切过去，内容区显示加载进度 */
const manualCg = ref(false)
/** CG 首批数据加载进度（0-100；null 表示算不出，显示不确定态） */
const cgPercent = ref(null)
/** CG 全失败：回退封面，避免一直停在加载中 */
const cgFailed = ref(false)

const hasCg = computed(() => (game.value?.cgs || []).length > 0)
const hasCover = computed(() => (game.value?.covers || []).length > 0)
const bothMedia = computed(() => hasCg.value && hasCover.value)
/** 公司 / 汉化组 / 标签三项都没有时，整张信息卡不渲染 */
const hasMeta = computed(() =>
  (companyEnabled && (game.value?.companies || []).length > 0)
  || (localizationEnabled && (game.value?.localizations || []).length > 0)
  || (game.value?.tags || []).length > 0
)

/** 是否加载 CG：偏好 CG，或根本没有封面（退回 CG） */
const prefersCg = computed(() => hasCg.value && (mediaMode.value === 'cg' || !hasCover.value))
/** CG 是否已接管画面：就绪，或用户手动要求先看加载 */
const cgVisible = computed(() => prefersCg.value && (!hasCover.value || cgReady.value || manualCg.value))
/** 封面层：有封面，且 CG 还没接管 */
const coverShown = computed(() => hasCover.value && !cgVisible.value)
/** 内容区正在等 CG：显示加载提示与进度 */
const cgPending = computed(() => prefersCg.value && cgVisible.value && !cgReady.value && !cgFailed.value)
/** 按钮高亮跟随「实际展示的内容」，而不是偏好 */
const shownMode = computed(() => (cgVisible.value ? 'cg' : 'cover'))

/** 首个 CG 媒体加载完成：正式切到 CG */
function onCgItemReady(item) {
  cgReady.value = true
  cgPercent.value = 100
  cgIndex.value = indexOfMedia(game.value?.cgs, item)
}

// ---------------- 灯箱（移动端可看大图 / 左右滑动，MOBILE-PLAN §6.5） ----------------
const lightboxVisible = ref(false)
const lightboxKind = ref('cover')
const lightboxIndex = ref(0)
const coverIndex = ref(0)
const cgIndex = ref(0)

const VIDEO_RE = /\.(mp4|webm)(\?|$)/i

function indexOfMedia(list, item) {
  const i = (list || []).findIndex((m) => m && item && m.original === item.original)
  return i < 0 ? 0 : i
}

const lightboxItems = computed(() => {
  const list = (lightboxKind.value === 'cg' ? game.value?.cgs : game.value?.covers) || []
  return list.map((m) => {
    const url = m.original || ''
    return {
      key: url,
      url,
      video: VIDEO_RE.test(url),
      filename: url.split('/').pop()?.split('?')[0] || '',
    }
  })
})

function openLightbox() {
  // 桌面端保持改造前行为：详情页大屏不可点开灯箱（MOBILE-PLAN 只要求移动端）
  if (!isPhoneLayout.value) return
  const kind = cgVisible.value ? 'cg' : 'cover'
  lightboxKind.value = kind
  lightboxIndex.value = kind === 'cg' ? cgIndex.value : coverIndex.value
  lightboxVisible.value = true
}

function onCoverItemReady(item) {
  coverIndex.value = indexOfMedia(game.value?.covers, item)
}

/** CG 全部加载失败：回退封面 */
function onCgFailed() {
  cgFailed.value = true
  manualCg.value = false
  cgReady.value = false
}

// 切换偏好或换游戏时重置，重新走「封面 → 加载 → CG」
watch([mediaMode, () => props.id], () => {
  cgReady.value = false
  manualCg.value = false
  cgFailed.value = false
  cgPercent.value = null
})

/** 切换立即写回游戏配置，刷新或换浏览器都保持 */
async function selectMedia(mode) {
  // 用户已经表过态：settings 后到时不得用全局默认覆盖
  mediaModePinned = true
  if (mode === 'cg') {
    // 未就绪时手动点 CG：立刻切过去，内容区显示加载进度
    if (!cgReady.value) manualCg.value = true
    if (mediaMode.value === mode) return
  } else {
    manualCg.value = false
    if (mediaMode.value === mode) return
  }
  mediaMode.value = mode
  try {
    await api.setMediaMode(props.id, mode)
  } catch (e) {
    notify.error(t("保存展示偏好失败：{0}", e.message))
  }
}

/** 状态文案：computed 而非常量，否则语言切换后不更新 */
const stateText = computed(() => ({
  RUNNING: t('运行中'),
  BUSY: t('其他账号正在游玩'),
  STOPPED: t('已停止'),
  FAILED: t('异常'),
  UNKNOWN: t('未知'),
  UNSUPPORTED: t('不支持'),
}))

const occupied = computed(() => game.value?.state === 'BUSY')
const running = computed(() => game.value?.state === 'RUNNING')

/**
 * 「进入游戏」按钮的实际可用状态。
 *
 * 会话状态变 RUNNING 只代表串流端已就绪，游戏本体（Wine 启动、资源加载）
 * 往往还要再等一会儿。部分游戏立刻点进去会看到黑屏或初始化中的画面，
 * 所以这里额外延迟 {@link ENTER_DELAY_MS} 再放行。
 */
const ENTER_DELAY_MS = 500
const enterReady = ref(false)
let enterTimer = null
watch(running, (isRunning) => {
  clearTimeout(enterTimer)
  if (!isRunning) {
    enterReady.value = false
    return
  }
  enterReady.value = false
  enterTimer = setTimeout(() => { enterReady.value = true }, ENTER_DELAY_MS)
}, { immediate: true })
onBeforeUnmount(() => clearTimeout(enterTimer))

const { busy, launches, toggle: sessionToggle, restart: sessionRestart } = useGameLaunch({
  idOf: () => props.id,
  onError: (msg) => notify.error(msg),
  onStarted: () => {
    if (game.value) game.value = { ...game.value, state: 'RUNNING', crashed: false }
    if (auth.user) refreshSaves()
  },
  onStopped: () => {
    if (game.value) game.value = { ...game.value, state: 'STOPPED', crashed: false }
    if (auth.user) refreshSaves()
    notify.success(t('游戏已关闭'))
  },
})

/** 当前进行中的启动/关闭进度 */
const action = computed(() => launches[props.id] || null)
const { latency } = useLatency(running)

/** 状态监听：定时拉 /session，刷新详情页游戏状态 */
useSessionRefresh(
  () => [props.id],
  (id, state, st) => {
    if (!game.value) return
    if (state === 'UNKNOWN' && game.value.state === 'RUNNING') return
    if (game.value.state === state && !!game.value.crashed === !!st.crashed) return
    game.value = { ...game.value, state, crashed: !!st.crashed }
  },
  { intervalMs: 3000 },
)

/**
 * 应用 /api/settings：启动方式、CG 声音、轮换开关，以及大屏展示的兜底。
 *
 * 展示偏好只在游戏自身没配、用户也没手动点过时才跟随全局默认。
 * settings 与 getGame 并行，谁后到都要尊重这个优先级，所以判断放在这里而不是调用处。
 */
function applyDetailSettings(s) {
  if (!s) return
  switchMode.value = s.switchMode || 'page'
  cgSound.value = s.cgSound === 'true'
  rotationEnabled.value = s.rotationEnabled !== 'false'
  if (mediaModeFromGame || mediaModePinned) return
  mediaMode.value = s.defaultMediaMode === 'cover' ? 'cover' : 'cg'
}

/**
 * 详情页加载：标题区只等 getGame，其余请求全部并行。
 *
 * 原本是 6 个请求串行（getGame → listSaves → playtime → settings →
 * resumeDownload → loadEstimate），首屏要等 6 个 RTT。现在 getGame 一回来
 * 就渲染标题 / 元信息 / 媒体区，其余各区域谁先回来谁替换骨架。
 *
 * 失败策略：getGame 失败整页报错；存档保持空数组、时长保持 null、
 * 设置回落到默认值——任何一项失败都不该让详情页打不开。
 */
async function load() {
  gameLoading.value = true
  savesLoading.value = true
  error.value = ''
  mediaModeFromGame = false
  mediaModePinned = false

  const savesPromise = api.listSaves(props.id).then(mergeSaves)
  const playtimePromise = api.playtime(props.id)
  const settingsPromise = loadSettings()
  // 这两个内部已吞异常，失败只会让对应面板少一行提示
  const downloadPromise = resumeDownload()
  const estimatePromise = loadEstimate()

  savesPromise
    .then((s) => { saves.value = s })
    .catch(() => { /* 存档面板退回空状态 */ })
    .finally(() => { savesLoading.value = false })
  playtimePromise
    .then((p) => { playtime.value = p })
    .catch(() => { /* 统计区不渲染 */ })
  settingsPromise
    .then(applyDetailSettings)
    .catch(() => { /* loadSettings 内部已回落 {}，这里只是兜底 */ })

  try {
    const g = await api.getGame(props.id)
    game.value = g
    // 游戏级选择优先；没配过则等 settings 决定（全局也没配就按 CG）
    if (g.mediaMode === 'cover' || g.mediaMode === 'cg') {
      mediaMode.value = g.mediaMode
      mediaModeFromGame = true
    }
  } catch (e) {
    error.value = e.message
  } finally {
    gameLoading.value = false
  }

  await Promise.allSettled([downloadPromise, estimatePromise])
}

async function start() {
  const started = await sessionToggle({ id: props.id, state: game.value?.state || 'STOPPED' })
  if (started) openPlay()
}

/** 按设置决定当前页跳转还是新标签页 */
function openPlay() {
  const href = playLink(props.id, 'game')
  if (switchMode.value === 'tab') {
    window.open(`${location.origin}${href}`, '_blank')
  } else {
    router.push(href)
  }
}

/** 崩溃后重启：先关闭残留会话，再启动并进入 */
async function restart() {
  const started = await sessionRestart({ id: props.id, state: game.value?.state })
  if (started) openPlay()
}

async function stop() {
  await sessionToggle({ id: props.id, state: 'RUNNING' })
}

async function doBackup() {
  savesBusy.value = true
  try {
    saves.value = mergeSaves(await api.backupSaves(props.id, saveLabel.value, saveDescription.value))
    saveLabel.value = ''
    saveDescription.value = ''
    notify.success(t('存档已备份'))
  } catch (e) {
    notify.error(t("备份失败：{0}", e.message))
  } finally {
    savesBusy.value = false
  }
}

function startEdit(b) {
  editingName.value = b.name
  editLabel.value = b.label || ''
  editDescription.value = b.description || ''
}

function cancelEdit() {
  editingName.value = ''
  editLabel.value = ''
  editDescription.value = ''
}

async function saveEdit(name) {
  savesBusy.value = true
  try {
    saves.value = mergeSaves(await api.updateSave(props.id, name, editLabel.value, editDescription.value))
    cancelEdit()
    notify.success(t('备份信息已更新'))
  } catch (e) {
    notify.error(t("更新失败：{0}", e.message))
  } finally {
    savesBusy.value = false
  }
}

/**
 * 切换存档：把备份解压回游戏目录。
 *
 * 切换是整目录覆盖，所以默认先给当前进度存一份「切换前进度」快照 ——
 * 否则切走再切回来，这期间在游戏里存的进度就永久丢了。
 */
async function doSwitch(b) {
  const desc = b.label ? `「${b.label}」` : t('该备份')
  if (!await confirmAction(
    auth.user
      ? t("切换到{0}？系统会先备份当前进度，再替换本账号的存档。其他账号不受影响。", desc)
      : t("切换当前存档到{0}？游戏目录里的存档会被这份备份覆盖，当前进度会先存成「切换前进度」，切错了可以再切回来。", desc),
    { title: t('切换存档'), confirmText: t('切换') },
  )) return
  savesBusy.value = true
  try {
    saves.value = mergeSaves(await api.switchSave(props.id, b.name))
    notify.success(t("已切换到{0}", desc))
  } catch (e) {
    notify.error(t("切换失败：{0}", e.message))
  } finally {
    savesBusy.value = false
  }
}

async function doDelete(b) {
  if (!await confirmAction(t("删除备份 {0}？此操作不可撤销。", b.name), {
    title: t('删除备份'), confirmText: t('删除'),
  })) return
  savesBusy.value = true
  try {
    saves.value = mergeSaves(await api.deleteSave(props.id, b.name))
    if (editingName.value === b.name) cancelEdit()
    notify.success(t('备份已删除'))
  } catch (e) {
    notify.error(t("删除失败：{0}", e.message))
  } finally {
    savesBusy.value = false
  }
}

/**
 * 恢复到原始存档（导入游戏时的初始状态）。
 *
 * 这是存档出问题时的兜底：列表里没有任何备份、或者存档被玩坏了，
 * 用它把游戏目录还原到刚接入时的样子。
 */
async function doRestoreOriginal() {
  if (!await confirmAction(
    auth.user
      ? t("恢复个人初始存档？系统会先备份当前进度，再将本账号的进度重置到首次启动时。")
      : t("恢复到「{0}」？游戏目录里的存档会被导入时的初始状态覆盖。", saves.value.original),
    { title: t('恢复初始存档'), confirmText: t('恢复') },
  )) return
  savesBusy.value = true
  try {
    saves.value = mergeSaves(await api.restoreOriginalSave(props.id))
    notify.success(t('已恢复初始存档'))
  } catch (e) {
    notify.error(t("恢复失败：{0}", e.message))
  } finally {
    savesBusy.value = false
  }
}

/**
 * 这份备份能不能删。
 *
 * 三类不可删：
 *  - 原始存档：导入时留的底，存档全丢时靠它恢复；
 *  - 当前正在游玩的那份：删掉它当前进度就失去了备份锚点；
 *  - 没有原始存档时的最后一份：删了就再没有任何可回退的状态。
 * 后端同样拦截，这里只是不给出按钮。
 */
function canDeleteBackup(b) {
  if (b.kind === 'ORIGINAL') return false
  if (b.name === saves.value.current) return false
  if (!saves.value.original && (saves.value.backups || []).length <= 1) return false
  return true
}

/** 下载某份备份：让浏览器直接 GET 备份文件 */
function downloadSave(b) {
  window.location.href = api.saveFileUrl(props.id, b.name)
}

/** 打开存档目录选择器；currentDirs 用后端返回的生效目录名回显勾选 */
function openDirPicker() {
  dirPickerVisible.value = true
}

async function refreshSaves() {
  const id = props.id
  try {
    const data = await api.listSaves(id)
    if (id === props.id) saves.value = mergeSaves(data)
  } catch (e) { notify.error(e.message) }
}

// ---------------- 游戏打包下载 ----------------

/** 打包任务进度只存后端内存；刷新后 jobId 丢了，靠这个接口找回并继续轮询 */
async function resumeDownload() {
  try {
    const job = await api.currentDownloadPackage(props.id)
    if (!job) {
      downloadJob.value = null
      downloadBusy.value = false
      return
    }
    downloadJob.value = job
    const running = job.state !== 'READY' && job.state !== 'FAILED' && job.state !== 'CANCELLED'
    downloadBusy.value = running
    if (running) pollDownload()
  } catch {
    // 查询失败不影响页面其它内容；用户重新点打包即可
  }
}

async function prepareDownload() {
  downloadBusy.value = true
  try {
    downloadJob.value = await api.packageGame(props.id)
    pollDownload()
  } catch (e) {
    downloadBusy.value = false
    notify.error(t("打包失败：{0}", e.message))
  }
}

/** 预估失败可忽略：面板只是少一行提示，不影响打包 */
async function loadEstimate() {
  try {
    packageEstimate.value = await api.packageEstimate(props.id)
  } catch {
    packageEstimate.value = null
  }
}

function pollDownload() {
  clearTimeout(downloadTimer)
  downloadTimer = setTimeout(async () => {
    if (!downloadJob.value) return
    try {
      const job = await api.downloadJob(props.id, downloadJob.value.jobId)
      downloadJob.value = job
      if (job.state === 'READY') {
        downloadBusy.value = false
        notify.success(t('打包完成，可以下载压缩包'))
      } else if (job.state === 'FAILED' || job.state === 'CANCELLED') {
        downloadBusy.value = false
        notify.error(job.state === 'FAILED'
          ? t('打包失败：') + (job.error || t('未知错误'))
          : t('打包已取消'))
      } else {
        pollDownload()
      }
    } catch (e) {
      downloadBusy.value = false
      notify.error(t("查询打包进度失败：{0}", e.message))
    }
  }, 1000)
}

function startDownload() {
  if (!downloadJob.value) return
  window.location.href = api.downloadPackageUrl(props.id, downloadJob.value.jobId)
}

onBeforeUnmount(() => clearTimeout(downloadTimer))

function fmtSize(n) {
  if (n < 1024) return n + ' B'
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB'
  if (n < 1024 * 1024 * 1024) return (n / 1024 / 1024).toFixed(2) + ' MB'
  return (n / 1024 / 1024 / 1024).toFixed(2) + ' GB'
}

/** 预计耗时的口语化展示；调用方自己加「约」等前缀 */
function fmtDuration(totalSeconds) {
  const s = Math.max(0, Math.round(totalSeconds))
  if (s < 60) return s + t(' 秒')
  const m = Math.floor(s / 60)
  if (m < 60) return s % 60 ? t("{0} 分 {1} 秒", m, s % 60) : t("{0} 分钟", m)
  const h = Math.floor(m / 60)
  return m % 60 ? t("{0} 小时 {1} 分", h, m % 60) : t("{0} 小时", h)
}

function fmtTime(iso) {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime()) || d.getFullYear() < 2000) return '—'
  const p = (x) => String(x).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

onMounted(load)

/**
 * 骨架入场分组：标题区与简介面板各自激活。
 *
 * 编号只覆盖自己子树，所以两段必须分别调；<template v-if> 挂不了 ref，
 * 因此 ref 落在里面的真实元素（.detail-hero / .panel）上。
 * nextTick 之后骨架 DOM 才存在（el 才有值），immediate 覆盖首屏直接进骨架。
 */
const heroSkeletonEl = ref(null)
const introSkeletonEl = ref(null)

watch(gameLoading, async (v) => {
  if (!v) return
  await nextTick()
  activateSkeleton(heroSkeletonEl.value)
  activateSkeleton(introSkeletonEl.value)
}, { immediate: true })
</script>

<template>
  <div class="shell">
    <header class="topbar">
      <router-link :to="back" class="ghost-btn">{{ back.label }}</router-link>
      <div class="spacer" />
      <!-- 编辑是维护类功能，移动端路由会拦到「请用桌面端」，直接不显示入口 -->
      <router-link
        v-if="!isPhoneLayout && (!auth.enforcing || auth.user?.role === 'ADMIN')"
        :to="`/game/${id}/edit`"
        class="ghost-btn gear-btn"
        :title="t('编辑此游戏')"
      >{{ t("⚙ 编辑") }}</router-link>
    </header>

    <!-- 骨架与真实内容同尺寸（.hero-center 已是 16:9、按钮用 lg 高度），数据到达不跳变 -->
    <template v-if="gameLoading">
      <div ref="heroSkeletonEl" class="detail-hero page-skeleton">
        <div class="hero-left">
          <div class="hero-title">
            <SkeletonBlock :width="34" :height="34" :radius="8" />
            <SkeletonBlock width="55%" :height="24" />
          </div>
          <SkeletonBlock width="40%" :height="13" style="margin-bottom:20px" />
          <!-- 复用真实 .stats / .actions 的盒模型（含边框与间距），骨架块只是填内容 -->
          <div class="stats">
            <div v-for="i in 3" :key="i" class="stat">
              <SkeletonBlock :width="56" :height="12" />
              <SkeletonBlock :width="72" :height="16" />
            </div>
          </div>
          <div class="actions">
            <SkeletonBlock class="sk-btn" style="width:100%" />
            <SkeletonBlock class="sk-btn" style="width:100%" />
          </div>
        </div>
        <div class="hero-media">
          <div class="hero-center">
            <SkeletonBlock class="sk-cover" width="100%" height="100%" :radius="0" />
          </div>
        </div>
      </div>
      <section ref="introSkeletonEl" class="panel page-skeleton">
        <div class="panel-head">
          <h2>{{ t("简介") }}</h2>
        </div>
        <SkeletonBlock :lines="3" :height="12" />
      </section>
    </template>
    <div v-else-if="error" class="empty">{{ error }}</div>
    <div v-else-if="!game" class="empty">{{ t("没有这个游戏") }}</div>

    <template v-else>
      <div class="detail-hero">
        <!-- 左：标题 + 时长 + 操作 -->
        <div class="hero-left">
          <div class="hero-title">
            <img
              v-if="game.iconPath"
              :src="game.iconPath"
              class="hero-icon"
              :alt="game.name"
            />
            <h1>{{ game.name }}</h1>
          </div>
          <div class="sub">
            {{ t("{0}×{1} · 状态 {2}", game.width, game.height, stateText[game.state] || game.state) }}<span
              v-if="running && latency != null"
              class="latency-inline"
              :class="latencyTone(latency)"
            >{{ t("· 时延 {0} ms", latency) }}</span>
          </div>

          <!-- 公司 / 汉化组 / 标签：三项都空则整卡不渲染 -->
          <div v-if="hasMeta" class="game-meta-card">
            <div v-if="companyEnabled && game.companies?.length" class="meta-line">
              <span class="meta-label">{{ t("公司") }}</span>
              <span class="meta-values">
                <template v-for="c in (game.companies || [])" :key="c.id">
                  <a
                    v-if="c.website"
                    :href="c.website"
                    target="_blank"
                    rel="noopener"
                    class="meta-link"
                    :title="c.description || undefined"
                  >{{ c.name }}<span v-if="c.alias" class="company-alias">（{{ c.alias }}）</span></a>
                  <span v-else :title="c.description || undefined">{{ c.name }}<span v-if="c.alias" class="company-alias">（{{ c.alias }}）</span></span>
                </template>
              </span>
            </div>
            <div v-if="localizationEnabled && game.localizations?.length" class="meta-line">
              <span class="meta-label">{{ t("汉化组") }}</span>
              <span class="meta-values">
                <template v-for="g in (game.localizations || [])" :key="g.id">
                  <a
                    v-if="g.website"
                    :href="g.website"
                    target="_blank"
                    rel="noopener"
                    class="meta-link"
                    :title="g.description || undefined"
                  >{{ g.name }}<span v-if="g.alias" class="company-alias">（{{ g.alias }}）</span></a>
                  <span v-else :title="g.description || undefined">{{ g.name }}<span v-if="g.alias" class="company-alias">（{{ g.alias }}）</span></span>
                </template>
              </span>
            </div>
            <div v-if="game.tags?.length" class="meta-line">
              <span class="meta-label">{{ t("标签") }}</span>
              <span class="meta-values">
                <span v-for="tag in (game.tags || [])" :key="tag" class="mini-tag">{{ tag }}</span>
              </span>
            </div>
          </div>

          <div class="stats" v-if="playtime">
            <div class="stat">
              <span class="stat-label">{{ t("累计游玩") }}</span>
              <span class="stat-value">{{ formatPlaytime(playtime.totalSeconds) }}</span>
            </div>
            <div class="stat">
              <span class="stat-label">{{ t("今日") }}</span>
              <span class="stat-value">{{ formatPlaytime(playtime.todaySeconds) }}</span>
            </div>
            <div class="stat">
              <span class="stat-label">{{ t("游玩次数") }}</span>
              <span class="stat-value">{{ playtime.sessions }}</span>
            </div>
          </div>

          <div class="actions">
            <button
              v-if="running && enterReady"
              class="btn primary sm"
              :disabled="busy || !!action"
              @click="openPlay"
            >{{ t("进入游戏") }}</button>
            <button
              v-else-if="running"
              class="btn primary sm"
              disabled
            >{{ t("游戏启动中…") }}</button>
            <button v-else-if="occupied" class="btn sm" disabled>{{ t("其他账号正在游玩") }}</button>
            <button v-else-if="game.state === 'FAILED' || game.crashed" class="btn primary sm" :disabled="busy || !!action" @click="restart">
              {{ action?.action === 'start' ? t('启动中 ') + action.percent + '%' : t('重新启动') }}
            </button>
            <button v-else class="btn primary sm" :disabled="busy || !!action" @click="start">
              {{ action?.action === 'start' ? t('启动中 ') + action.percent + '%' : t('启动游戏') }}
            </button>
            <button v-if="running" class="btn danger" :disabled="busy || !!action" @click="stop">
              {{ action?.action === 'stop' ? t('关闭中 ') + action.percent + '%' : t('关闭游戏') }}
            </button>
          </div>
          <div v-if="action" class="action-progress">
            <div class="action-progress-track">
              <span class="action-progress-fill" :style="{ width: action.percent + '%' }" />
            </div>
            <div class="action-progress-label">
              <span>{{ action.label }}</span>
              <span>{{ action.percent }}%</span>
            </div>
          </div>

          <div v-if="!running && (game.state === 'FAILED' || game.crashed)" class="warn-box">
            {{ t("会话已退出（游戏自己关闭或崩溃）。游戏内进度若未存档会丢失， 点击「重新启动」重新拉起会话；存档可在下方「存档备份」里恢复。") }}</div>
          <div v-else-if="occupied" class="muted-sm">{{ t("其他账号正在游玩，请等待游戏关闭") }}</div>
          <div v-else-if="!running" class="muted-sm" style="margin-top:14px">
            {{ t("游戏未启动，点击「启动游戏」开始会话。") }}</div>

          <p style="color:var(--muted);font-size:12.5px;margin-top:22px">
            {{ t("离开页面不会中断游戏，随时回来都能继续。") }}</p>
        </div>

        <!-- 中：封面 / CG 大屏展示，右上角切换 -->
        <div class="hero-media">
          <div v-if="bothMedia" class="seg" style="align-self:flex-end">
            <button
              :class="{ on: shownMode === 'cover' }"
              @click="selectMedia('cover')"
            >{{ t("封面") }}</button>
            <button
              :class="{ on: shownMode === 'cg' }"
              @click="selectMedia('cg')"
            >CG</button>
          </div>
          <div :class="['hero-center', { 'hero-center-clickable': isPhoneLayout }]" @click="openLightbox">
            <MediaRotator
              v-if="coverShown"
              key="cover"
              :items="game.covers"
              :name="game.name"
              :interval="game.coverRotationInterval || 6"
              :mode="game.coverRotationMode || 'seq'"
              video-behavior="autoNext"
              :show-dots="game.covers.length > 1"
              :enabled="rotationEnabled"
              sizes="(max-width: 900px) 100vw, 45vw"
              priority="high"
              original-only
              @item-ready="onCoverItemReady"
            />
            <MediaRotator
              v-if="prefersCg"
              key="cg"
              :class="['hero-cg-layer', { 'is-hidden': !cgVisible }]"
              :items="game.cgs"
              :name="game.name"
              :interval="8"
              :mode="game.cgRotationOrder || 'seq'"
              :video-behavior="game.cgRotationMode || 'autoNext'"
              :default-sound="cgSound"
              :show-dots="game.cgs.length > 1"
              :enabled="rotationEnabled"
              sizes="(max-width: 900px) 100vw, 45vw"
              priority="high"
              original-only
              @item-ready="onCgItemReady"
              @load-progress="(p) => { cgPercent = p }"
              @all-failed="onCgFailed"
            />
            <div v-if="cgPending" class="cg-loading">
              <div class="cg-loading-title">{{ t("CG 正在加载中…") }}</div>
              <div class="cg-loading-track">
                <span
                  class="cg-loading-fill"
                  :class="{ indeterminate: cgPercent === null }"
                  :style="cgPercent === null ? {} : { width: cgPercent + '%' }"
                />
              </div>
              <div class="muted-sm">
                {{ cgPercent === null ? t('正在读取数据…') : cgPercent + '%' }}
              </div>
            </div>
            <div v-if="!hasCover && !hasCg" class="hero-placeholder">
              <span>{{ game.name.slice(0, 1) }}</span>
              <p class="muted-sm">{{ t("还没有宣传图或 CG") }}</p>
            </div>
          </div>
        </div>
      </div>

      <section class="panel">
        <div class="panel-head">
          <h2>{{ t("简介") }}</h2>
        </div>
        <div v-if="game.description" class="desc">{{ game.description }}</div>
        <div v-else class="desc" style="color:var(--muted)">{{ t("暂无简介。") }}</div>
      </section>

      <!-- 游戏文件下载：先打包，再下载 -->
      <section class="panel">
        <div class="panel-head">
          <h2>{{ t("游戏文件下载") }}</h2>
          <span class="muted-sm">{{ t("打包成 zip 后下载") }}</span>
        </div>
        <p v-if="auth.user" class="muted-sm">{{ t("游戏压缩包不含存档。请在下方单独下载个人备份。") }}</p>
        <p v-else class="muted-sm">
          {{ t("把游戏目录原样打包。门户生成的") }}<code>game.env</code> {{ t("与") }}<code>wineprefix/</code>
          {{ t("不包含在内，换机器后需要重新接入。") }}</p>
        <p
          v-if="packageEstimate && packageEstimate.totalBytes > 0"
          class="muted-sm"
          style="margin-top:6px"
        >
          {{ t("本地文件 {0} · {1} 个文件", fmtSize(packageEstimate.totalBytes), packageEstimate.totalFiles) }}<span
            v-if="packageEstimate.estimatedSeconds > 0"
          > {{ t("· 预计打包约 {0}", fmtDuration(packageEstimate.estimatedSeconds)) }}</span>
        </p>
        <div class="backup-bar" style="margin-top:12px;align-items:center">
          <button class="btn" :disabled="downloadBusy || running || occupied" @click="prepareDownload">
            {{ downloadBusy
              ? t('打包中 ') + downloadPercent + '%'
              : (downloadJob?.state === 'READY' ? t('重新打包') : t('第一步：打包为 zip')) }}
          </button>
          <button
            v-if="downloadJob?.state === 'READY'"
            class="btn primary sm"
            @click="startDownload"
          >{{ t("第二步：下载压缩包") }}</button>
          <span v-if="running" class="muted-sm">{{ t("请先关闭游戏再打包") }}</span>
          <span v-else-if="downloadJob?.state === 'READY'" class="muted-sm">
            {{ fmtSize(downloadJob.doneBytes)
            }}<template v-if="downloadJob.totalFiles > 0"> {{ t("· {0} 个文件", downloadJob.totalFiles) }}</template>
          </span>
        </div>
        <div
          v-if="downloadBusy || (downloadJob && downloadJob.state !== 'READY' && downloadJob.state !== 'FAILED')"
          class="action-progress"
        >
          <div class="action-progress-track">
            <span class="action-progress-fill" :style="{ width: downloadPercent + '%' }" />
          </div>
          <div class="action-progress-label">
            <span>
              {{ downloadJob?.state === 'QUEUED' ? t('排队中') : t('正在打包游戏文件') }}
              <template v-if="downloadTiming && downloadTiming.elapsed > 0">
                {{ t("· 已用 {0}", fmtDuration(downloadTiming.elapsed)) }}<template v-if="downloadTiming.remaining > 0">
                  {{ t("· 预计剩余 {0}", fmtDuration(downloadTiming.remaining)) }}</template>
              </template>
            </span>
            <span>{{ downloadPercent }}%</span>
          </div>
        </div>
        <p v-if="downloadJob?.state === 'FAILED'" class="muted-sm" style="color:var(--warn)">
          {{ downloadJob.error || t('打包失败') }}
        </p>
        <p class="muted-sm" style="margin-top:10px">
          {{ t("打包完成后可下载 {0}；产物保留 24 小时，过期自动清理。", downloadJob?.fileName || t('游戏压缩包')) }}</p>
      </section>

      <!-- 存档管理与切换 -->
      <section class="panel">
        <div class="panel-head">
          <h2>{{ t("存档管理与切换") }}</h2>
          <template v-if="savesLoading">
            <SkeletonBlock :width="140" :height="13" />
          </template>
          <template v-else>
            <span class="muted-sm">
              {{ t("存档目录：{0}", saves.saveDirs.length ? saves.saveDirs.join('、') : t('未找到')) }}</span>
            <button v-if="!auth.user || auth.user.role === 'ADMIN'" class="link-btn"
                    :disabled="running || occupied" @click="openDirPicker">{{ t("手动选择") }}</button>
            <button class="link-btn" @click="savesOpen = !savesOpen">
              {{ savesOpen ? t('收起 ▴') : t('展开 ▾') }}
            </button>
          </template>
        </div>

        <p v-if="auth.user" class="muted-sm">{{ t("首次启动会自动初始化个人存档，进度和备份仅当前账号可用。") }}</p>
        <!-- 存档还没回来：先占位，避免「暂无存档备份」闪一下再跳成列表 -->
        <SkeletonBlock v-if="savesLoading" :lines="2" :height="12" />

        <p v-else-if="!savesOpen" class="muted-sm">
          {{ saves.backups?.length ? saves.backups.length + t(' 份备份（可切换）') : t('暂无存档备份') }}
          <template v-if="currentBackup"> {{ t("· 当前：{0}", currentBackup.label || currentBackup.name) }}</template>
        </p>

        <template v-else>
          <p v-if="currentBackup" class="save-current-line">
            {{ t("当前游玩中：") }}<strong>{{ currentBackup.label || currentBackup.name }}</strong>
            <span class="muted-sm">（{{ fmtTime(currentBackup.createdAt) }}）</span>
          </p>
          <p v-else class="muted-sm">
            {{ t("还没有切换到任何备份 —— 游戏里正在用的存档就是当前进度。") }}</p>
          <div class="backup-bar">
            <input
              v-model="saveLabel"
              class="input"
              :placeholder="t('标签（可选，如 第一章结束）')"
              maxlength="40"
              @keyup.enter="doBackup"
            />
            <input
              v-model="saveDescription"
              class="input"
              :placeholder="t('描述（可选，如 全 CG 收集 / 走完 A 线）')"
              maxlength="500"
              @keyup.enter="doBackup"
            />
            <button class="btn" :disabled="savesBusy || !saves.saveDirs.length" @click="doBackup">
              {{ t("立即备份") }}</button>
          </div>

          <p v-if="!saves.saveDirs.length && !auth.user" class="muted-sm" style="margin-top:10px">
            {{ t("游戏目录下没有 savedata_cn / savedata_jp / savedata / save 目录，无法备份。") }}</p>

          <table v-if="saves.backups.length" class="saves">
            <thead>
              <tr>
                <th>{{ t("时间") }}</th><th>{{ t("类型") }}</th><th>{{ t("标签与描述") }}</th><th>{{ t("大小") }}</th>
                <th style="text-align:right">{{ t("操作") }}</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="b in saves.backups"
                :key="b.name"
                :class="{ 'is-current': b.name === saves.current }"
              >
                <td class="mono">{{ fmtTime(b.createdAt) }}</td>
                <td>
                  <span class="save-kind" :class="b.kind">
                    {{ saveKindText[b.kind] || b.kind }}
                  </span>
                </td>
                <td>
                  <template v-if="editingName === b.name">
                    <input
                      v-model="editLabel"
                      class="input"
                      :placeholder="t('标签')"
                      maxlength="40"
                      style="margin-bottom:6px"
                    />
                    <input
                      v-model="editDescription"
                      class="input"
                      :placeholder="t('描述')"
                      maxlength="500"
                    />
                  </template>
                  <template v-else>
                    <span v-if="b.name === saves.current" class="save-current-badge">{{ t("当前游玩中") }}</span>
                    <span v-if="b.label" class="tag">{{ b.label }}</span>
                    <span v-else class="muted-sm">{{ t("无标签") }}</span>
                    <div v-if="b.description" class="muted-sm" style="margin-top:4px">
                      {{ b.description }}
                    </div>
                  </template>
                </td>
                <td class="mono">{{ fmtSize(b.sizeBytes) }}</td>
                <td style="text-align:right; white-space:nowrap">
                  <template v-if="editingName === b.name">
                    <button class="link-btn" :disabled="savesBusy" @click="saveEdit(b.name)">{{ t("保存") }}</button>
                    <button class="link-btn" :disabled="savesBusy" @click="cancelEdit">{{ t("取消") }}</button>
                  </template>
                  <template v-else>
                    <button class="link-btn" :disabled="savesBusy" @click="downloadSave(b)">{{ t("下载") }}</button>
                    <button class="link-btn" :disabled="savesBusy || running || occupied" @click="doSwitch(b)">{{ t("切换到此存档") }}</button>
                    <button class="link-btn" :disabled="savesBusy" @click="startEdit(b)">{{ t("编辑") }}</button>
                    <!-- 原始存档 / 当前游玩中 / 无原始时的最后一份 都不可删，后端也会拒绝 -->
                    <button
                      v-if="canDeleteBackup(b)"
                      class="link-btn danger"
                      :disabled="savesBusy"
                      @click="doDelete(b)"
                    >{{ t("删除") }}</button>
                  </template>
                </td>
              </tr>
            </tbody>
          </table>

          <p v-else class="muted-sm" style="margin-top:10px">{{ t("还没有备份。") }}</p>

          <!-- 没有任何手动备份时的兜底：回到导入游戏时留的原始存档 -->
          <div class="save-original-box">
            <div v-if="saves.original">
              <span class="muted-sm">
                {{ t("原始存档：") }}<strong>{{ saves.original }}</strong>
                　　{{ auth.user ? t("这是首次启动时创建的个人初始存档。") : t("这是游戏导入时自动留底的初始状态，不可删除，存档出问题时用它回退。") }}</span>
              <button
                class="btn sm"
                style="margin-left:10px"
                :disabled="savesBusy || running || occupied"
                @click="doRestoreOriginal"
              >{{ t("恢复初始存档") }}</button>
            </div>
            <span v-else-if="!auth.user" class="muted-sm">
              {{ t("这个游戏没有原始存档备份（导入时未发现存档目录，或导入了不含存档的包）。") }}</span>
          </div>

          <p v-if="!auth.user" class="muted-sm" style="margin-top:14px">
            {{ t("切换前会自动对当前存档做一份") }}<code>pre-restore</code> {{ t("快照，切错了可以再切回来； 游戏运行中会拒绝切换（先关闭游戏）。「原始」是导入游戏时自动留存的原始存档。") }}</p>
        </template>
      </section>

      <SaveDirPicker
        v-model:visible="dirPickerVisible"
        :game-id="props.id"
        :current-dirs="saves.saveDirNames"
        @saved="refreshSaves"
      />

      <!-- 大图灯箱：键盘 ← → / Esc 在桌面可用，触摸左右滑动在移动端可用 -->
      <MediaLightbox
        v-model:visible="lightboxVisible"
        v-model:index="lightboxIndex"
        :items="lightboxItems"
      />
    </template>
  </div>
</template>

<style scoped>
/*
 * 详情页骨架的少量补丁：尺寸对齐真实内容，颜色一律取主题变量。
 * 通用 .sk / .sk-cover / .sk-btn 在 styles.css，这里只覆盖本页特有的差异。
 */
.sk-btn {
  /* 真实按钮用 var(--r-ctl)，全局 .sk-btn 的胶囊圆角会在数据到达时跳一下 */
  border-radius: var(--r-ctl);
}

/* 点大屏打开灯箱：光标提示可点，否则用户不知道这里能放大 */
.hero-center-clickable { cursor: zoom-in; }

/*
 * 详情页移动端（MOBILE-PLAN §6.5）。
 *
 * 单列布局由 styles.css 的 .detail-hero（760px 断点）负责，这里只补窄屏下
 * 会溢出的文字块与操作区。全部规则都在 700px 内，桌面端完全不受影响。
 */
@media (max-width: 700px) {
  /* 状态行（分辨率 · 状态 · 时延）在窄屏会顶出容器，允许换行 */
  .hero-left .sub {
    white-space: normal;
    overflow-wrap: anywhere;
  }

  /*
   * 统计块：桌面每行是「label 左、value 右」两端对齐，窄屏下数值较长时
   * 这一行放不下。允许单行内折行（label 与 value 各占一行），而不是
   * 让数值溢出到卡片外。
   */
  .hero-left .stat {
    min-width: 0;
    flex-wrap: wrap;
  }
  .hero-left .stat-value {
    overflow-wrap: anywhere;
  }

  /* 公司 / 汉化组 / 标签信息卡：标签列与值列在窄屏允许折行，不再单行省略 */
  .meta-line {
    flex-wrap: wrap;
    gap: 4px 12px;
  }
  .meta-values {
    min-width: 0;
    overflow-wrap: anywhere;
  }

  /*
   * 启动 / 关闭按钮全宽由 styles.css 的 .hero-left .actions .btn 负责；
   * 这里只把 .actions 的容器宽度铺满，避免它随内容收缩。
   */
  .hero-left .actions { width: 100%; }
}
</style>
