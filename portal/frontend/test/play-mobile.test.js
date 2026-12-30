/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

import test from 'node:test'
import assert from 'node:assert/strict'
import {
  VIEW_CLIENT_KEY, TOUCHPAD_KEY, LEASE_REFRESH_MS, LEASE_TTL_MS,
  randomClientId, getViewClientId, leaseFailure, releaseLeaseBeacon,
  readTouchpadEnabled, writeTouchpadEnabled, createWakeLock, moveCursor,
  TOUCH_CURSOR_GAIN,
} from '../src/play-mobile.js'

/** 最小 Storage 实现：node 环境没有 sessionStorage */
function fakeStorage(initial = {}) {
  const map = new Map(Object.entries(initial))
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
    get size() { return map.size },
  }
}

test('租约心跳 30 秒、TTL 90 秒，留出两次失败重试余量', () => {
  assert.equal(LEASE_REFRESH_MS, 30_000)
  assert.equal(LEASE_TTL_MS, 90_000)
  assert.ok(LEASE_REFRESH_MS * 3 <= LEASE_TTL_MS)
})

test('getViewClientId 首次生成并写入 sessionStorage，之后复用同一个 id', () => {
  const storage = fakeStorage()
  let calls = 0
  const make = () => { calls++; return `id-${calls}` }
  const first = getViewClientId(storage, make)
  const second = getViewClientId(storage, make)
  assert.equal(first, 'id-1')
  assert.equal(second, 'id-1', '刷新（重新调用）必须复用，不能换客户端')
  assert.equal(calls, 1)
  assert.equal(storage.getItem(VIEW_CLIENT_KEY), 'id-1')
})

test('两个存储（两个标签页）得到不同 clientId', () => {
  const a = fakeStorage()
  const b = fakeStorage()
  const idA = getViewClientId(a, () => 'a')
  const idB = getViewClientId(b, () => 'b')
  assert.notEqual(idA, idB)
})

test('storage 不可用时返回临时 id，不抛错', () => {
  assert.doesNotThrow(() => getViewClientId(null, () => 'tmp'))
  assert.equal(getViewClientId(null, () => 'tmp'), 'tmp')
})

test('randomClientId 生成非空且两次不同', () => {
  const a = randomClientId()
  const b = randomClientId()
  assert.ok(a.length > 8)
  assert.notEqual(a, b)
})

test('leaseFailure：409 冲突、把其它错误都当作可放行', () => {
  assert.equal(leaseFailure({ status: 409 }), 'conflict')
  // 旧后端没有租约接口 / 维护期 / 断网：不能因为租约把串流拦死
  assert.equal(leaseFailure({ status: 404 }), 'bypass')
  assert.equal(leaseFailure({ status: 500 }), 'bypass')
  assert.equal(leaseFailure(new Error('network')), 'bypass')
  assert.equal(leaseFailure(null), 'bypass')
})

test('releaseLeaseBeacon 用 keepalive DELETE 带 clientId 与写令牌', () => {
  const calls = []
  const fakeFetch = (url, init) => {
    calls.push({ url, init })
    return Promise.resolve({ ok: true })
  }
  const ok = releaseLeaseBeacon('g 1', 'c1', { fetchImpl: fakeFetch, token: 'tk' })
  assert.equal(ok, true)
  assert.equal(calls.length, 1)
  assert.equal(calls[0].url, '/api/games/g%201/view/lease')
  assert.equal(calls[0].init.method, 'DELETE')
  assert.equal(calls[0].init.keepalive, true, '页面卸载后仍要发出')
  assert.equal(calls[0].init.credentials, 'same-origin')
  assert.deepEqual(JSON.parse(calls[0].init.body), { clientId: 'c1' })
  assert.equal(calls[0].init.headers['X-MoeShelf-Write-Token'], 'tk')
})

test('releaseLeaseBeacon 缺参数 / fetch 抛错时返回 false，不向上抛', () => {
  assert.equal(releaseLeaseBeacon('', 'c1', { fetchImpl: () => {} }), false)
  assert.equal(releaseLeaseBeacon('g1', '', { fetchImpl: () => {} }), false)
  assert.equal(releaseLeaseBeacon('g1', 'c1', {
    fetchImpl: () => { throw new Error('offline') },
  }), false)
})

test('虚拟按键开关默认关闭，写入后读得到，关闭即删除', () => {
  const storage = fakeStorage()
  assert.equal(readTouchpadEnabled(storage), false)
  writeTouchpadEnabled(storage, true)
  assert.equal(readTouchpadEnabled(storage), true)
  assert.equal(storage.getItem(TOUCHPAD_KEY), '1')
  writeTouchpadEnabled(storage, false)
  assert.equal(readTouchpadEnabled(storage), false)
  assert.equal(storage.getItem(TOUCHPAD_KEY), null)
  // 坏存储不抛错
  assert.equal(readTouchpadEnabled(null), false)
  assert.equal(writeTouchpadEnabled(null, true), false)
})

// ---------------- Wake Lock 状态机 ----------------

function sentinel() {
  const listeners = []
  return {
    released: false,
    addEventListener: (name, fn) => { if (name === 'release') listeners.push(fn) },
    release() { this.released = true; for (const fn of listeners) fn() },
  }
}

test('Wake Lock 不支持时静默降级为 unsupported，不抛错', async () => {
  const lock = createWakeLock({})
  assert.equal(await lock.acquire(), 'unsupported')
  assert.equal(lock.state, 'unsupported')
})

test('申请成功进入 held，释放后可以再次申请（切后台回来）', async () => {
  let requested = 0
  let current = sentinel()
  const lock = createWakeLock({
    request: () => { requested++; return Promise.resolve(current) },
  })
  assert.equal(await lock.acquire(), 'held')
  assert.equal(requested, 1)
  // 已有锁时重复申请不再请求
  assert.equal(await lock.acquire(), 'held')
  assert.equal(requested, 1)

  lock.release()
  assert.equal(lock.state, 'released')
  assert.equal(current.released, true)

  current = sentinel()
  lock.onVisibility('visible')
  await Promise.resolve()
  await Promise.resolve()
  assert.equal(requested, 2, '恢复可见必须重新申请')
  assert.equal(lock.state, 'held')
})

test('页面隐藏时不申请；系统释放锁后状态变 released', async () => {
  let requested = 0
  const current = sentinel()
  const lock = createWakeLock({
    request: () => { requested++; return Promise.resolve(current) },
  })
  lock.onVisibility('hidden')
  assert.equal(requested, 0)

  await lock.acquire()
  current.release()
  assert.equal(lock.state, 'released')
})

test('申请被拒（非安全上下文/用户拒绝）静默降级为 denied', async () => {
  const lock = createWakeLock({ request: () => Promise.reject(new Error('denied')) })
  assert.equal(await lock.acquire(), 'denied')
  assert.equal(lock.state, 'denied')
})

test('dispose 后不再申请；等锁期间卸载会立即归还', async () => {
  let resolveRequest
  const pending = new Promise((resolve) => { resolveRequest = resolve })
  let requested = 0
  const lock = createWakeLock({
    request: () => { requested++; return pending },
  })
  const acquiring = lock.acquire()
  lock.dispose()
  const s = sentinel()
  resolveRequest(s)
  await acquiring
  assert.equal(s.released, true, '卸载后才拿到的锁必须立刻释放')
  lock.onVisibility('visible')
  assert.equal(requested, 1, 'dispose 后不能再申请')
})

// ---------------- 触摸板光标 ----------------

test('moveCursor 按增益放大位移并夹在视口内', () => {
  const bounds = { width: 800, height: 600 }
  const p = moveCursor({ x: 400, y: 300 }, 10, -10, bounds)
  assert.equal(p.x, 400 + 10 * TOUCH_CURSOR_GAIN)
  assert.equal(p.y, 300 - 10 * TOUCH_CURSOR_GAIN)

  const left = moveCursor({ x: 5, y: 5 }, -100, -100, bounds)
  assert.deepEqual(left, { x: 0, y: 0 })

  const right = moveCursor({ x: 795, y: 595 }, 100, 100, bounds)
  assert.deepEqual(right, { x: 799, y: 599 })
})

test('moveCursor 对空参数与零尺寸容错', () => {
  const p = moveCursor(null, 10, 10, null)
  // 没有视口信息时按 1×1 处理：光标被夹在原点，不会产生 NaN
  assert.deepEqual(p, { x: 0, y: 0 })
  const zero = moveCursor({ x: 10, y: 10 }, -100, -100, { width: 0, height: 0 })
  assert.deepEqual(zero, { x: 0, y: 0 })
})
