/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

/**
 * 游玩页的移动端专用逻辑（纯逻辑，便于 node --test 单测）。
 *
 * 这里只放「不依赖 Vue 组件生命周期」的部分：观看租约的 clientId、
 * Wake Lock 状态机、断网/离场时的租约释放、虚拟按键开关。
 * DOM 事件绑定与界面状态仍留在 PlayView.vue，避免模块变成第二套组件。
 */

import { storageKey } from './legacy-storage.js'

/** clientId 存 sessionStorage：刷新保留，新标签页/新窗口视为另一台客户端 */
export const VIEW_CLIENT_KEY = 'moeshelf.viewClientId'

/** 虚拟按键开关（默认关闭，见 TOUCHPAD-DEFAULT 说明） */
export const TOUCHPAD_KEY = 'moeshelf.touchpad'

/**
 * 租约心跳间隔与后端 TTL（ViewLeaseService.TTL = 90s）。
 *
 * 30 秒刷新一次，连续两次失败仍留 30 秒余量：手机切后台、短暂丢包时
 * 不会因为一次请求丢失就被别的设备抢走。
 */
export const LEASE_REFRESH_MS = 30_000
export const LEASE_TTL_MS = 90_000

const WRITE_HEADER = 'X-MoeShelf-Write-Token'

/** 生成一个足够随机的客户端标识；crypto.randomUUID 不可用时退化为时间戳 + 随机串 */
export function randomClientId() {
  try {
    if (globalThis.crypto && typeof globalThis.crypto.randomUUID === 'function') {
      return globalThis.crypto.randomUUID()
    }
  } catch {
    // 非安全上下文（http 局域网）没有 randomUUID：走下面的兜底
  }
  return `c-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

/**
 * 取（或首次生成）本标签页的 clientId。
 *
 * 用 sessionStorage 而不是 localStorage：同一个浏览器开两个标签页应该算
 * 两台客户端，否则两个标签页会互相「续」同一份租约，第二路串流就被放行了。
 *
 * @param {Storage|null} storage 默认 sessionStorage；测试可注入
 * @param {() => string} makeId   测试可注入固定 id
 */
export function getViewClientId(storage, makeId = randomClientId) {
  if (!storage) {
    // 没有存储（隐私模式 / SSR）：给一个临时 id。调用方在内存里保存它，
    // 本次页面生命周期内仍然稳定；刷新后换新 id，等价于「新客户端」。
    return makeId()
  }
  try {
    const existing = storage.getItem(storageKey(VIEW_CLIENT_KEY))
    if (existing) return existing
    const id = makeId()
    storage.setItem(storageKey(VIEW_CLIENT_KEY), id)
    return id
  } catch {
    // 存储被禁用：同上，返回临时 id，至少本次会话内一致
    return makeId()
  }
}

/** 浏览器默认的 sessionStorage；不可用时返回 null（SSR / 测试环境） */
export function defaultSessionStorage() {
  try {
    return globalThis.sessionStorage || null
  } catch {
    return null
  }
}

export function defaultLocalStorage() {
  try {
    return globalThis.localStorage || null
  } catch {
    return null
  }
}

/**
 * 租约失败分类。
 *
 * 只有 409 表示「另一台设备正持有」；403 是串流被代理层拒绝（Cookie 失效），
 * 其它错误（旧后端 404、维护期 5xx、断网）都属于「租约机制不可用」，
 * 必须放行——租约是增强功能，不能因为它把原本能看的串流搞挂。
 */
export function leaseFailure(err) {
  const status = Number(err && err.status)
  if (status === 409) return 'conflict'
  if (status === 403) return 'denied'
  return 'bypass'
}

/**
 * 释放租约。
 *
 * sendBeacon 只支持 POST，而释放接口是 DELETE + body，所以只能用
 * `fetch(..., { keepalive: true })`：页面卸载后浏览器仍会把请求发完。
 * 失败静默——服务端还有 90 秒 TTL 兜底。
 *
 * @param {object} opts 测试注入点：fetchImpl / token / base
 */
export function releaseLeaseBeacon(gameId, clientId, opts = {}) {
  const fetchImpl = opts.fetchImpl || globalThis.fetch
  if (!gameId || !clientId || typeof fetchImpl !== 'function') return false
  const base = opts.base || ''
  const headers = { 'Content-Type': 'application/json', 'X-MoeShelf-CSRF': '1' }
  if (opts.token) headers[WRITE_HEADER] = opts.token
  try {
    const p = fetchImpl(`${base}/api/games/${encodeURIComponent(gameId)}/view/lease`, {
      method: 'DELETE',
      keepalive: true,
      credentials: 'same-origin',
      headers,
      body: JSON.stringify({ clientId }),
    })
    // 卸载期间不能 await；挂一个空 catch 防止 unhandled rejection
    if (p && typeof p.catch === 'function') p.catch(() => {})
    return true
  } catch {
    return false
  }
}

/** 虚拟按键开关：默认关闭（真机验证未完成，Selkies 原生触摸可能已够用） */
export function readTouchpadEnabled(storage) {
  try {
    return storage?.getItem(storageKey(TOUCHPAD_KEY)) === '1'
  } catch {
    return false
  }
}

export function writeTouchpadEnabled(storage, on) {
  try {
    if (!storage) return false
    if (on) storage.setItem(storageKey(TOUCHPAD_KEY), '1')
    else storage.removeItem(storageKey(TOUCHPAD_KEY))
    return true
  } catch {
    return false
  }
}

/**
 * Wake Lock 状态机（Screen Wake Lock API）。
 *
 * 状态取值：idle / held / released / denied / unsupported。
 * 纯逻辑，不直接摸 navigator：request 由调用方注入，测试里给假实现即可。
 *
 * 关键点：
 * - 不支持时静默降级为 'unsupported'，绝不弹错；
 * - 系统在页面隐藏时会自动释放锁，恢复可见必须重新申请；
 * - release() 之后再 acquire() 不再生效（组件已卸载）。
 *
 * @param {{request?: () => Promise<any>, onStateChange?: (s: string) => void}} env
 */
export function createWakeLock(env = {}) {
  const request = typeof env.request === 'function' ? env.request : null
  const onChange = typeof env.onStateChange === 'function' ? env.onStateChange : () => {}
  let state = 'idle'
  let sentinel = null
  let disposed = false

  function setState(next) {
    state = next
    try {
      onChange(next)
    } catch {
      // 观察者异常不能影响锁本身
    }
  }

  async function acquire() {
    if (disposed) return state
    if (!request) {
      setState('unsupported')
      return state
    }
    if (sentinel) {
      setState('held')
      return state
    }
    try {
      const got = await request()
      if (disposed) {
        // 等锁期间组件已卸载：立刻还回去，避免后台标签一直亮屏
        try {
          await got?.release?.()
        } catch {
          // 忽略
        }
        return state
      }
      sentinel = got || null
      if (!sentinel) {
        setState('denied')
        return state
      }
      // 浏览器可能在切后台时自己释放；清掉引用，恢复可见才能重新申请
      try {
        sentinel.addEventListener?.('release', () => {
          sentinel = null
          if (!disposed) setState('released')
        })
      } catch {
        // 老实现没有 addEventListener：忽略，下次 acquire 会重新申请
      }
      setState('held')
    } catch {
      // 权限被拒 / 非安全上下文：静默降级，不弹窗
      setState('denied')
    }
    return state
  }

  function release() {
    const s = sentinel
    sentinel = null
    setState('released')
    try {
      s?.release?.()
    } catch {
      // 忽略
    }
  }

  /** 组件卸载：释放并拒绝后续申请 */
  function dispose() {
    disposed = true
    release()
  }

  /** visibilitychange 回调：只在恢复可见且没锁时重新申请 */
  function onVisibility(visibility) {
    if (disposed) return
    if (visibility === 'visible' && state !== 'held') acquire()
  }

  return {
    acquire,
    release,
    dispose,
    onVisibility,
    get state() {
      return state
    },
  }
}

/**
 * 把触摸板上的位移换算成 iframe 内的虚拟光标位置。
 *
 * 放大系数让一根手指能横跨画面：手机屏幕上的 1px 只对应光标 1px 的话，
 * 从左侧移到右侧要滑好几下。结果夹在 iframe 视口内，避免光标跑出画面后
 * 事件落到不存在的位置。
 */
export const TOUCH_CURSOR_GAIN = 1.6

export function moveCursor(pos, dx, dy, bounds, gain = TOUCH_CURSOR_GAIN) {
  const w = Math.max(1, Number(bounds?.width) || 1)
  const h = Math.max(1, Number(bounds?.height) || 1)
  const x = Number(pos?.x) || 0
  const y = Number(pos?.y) || 0
  const nx = Math.min(w - 1, Math.max(0, x + (Number(dx) || 0) * gain))
  const ny = Math.min(h - 1, Math.max(0, y + (Number(dy) || 0) * gain))
  return { x: Math.round(nx), y: Math.round(ny) }
}
