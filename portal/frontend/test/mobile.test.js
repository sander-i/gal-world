/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

import test from 'node:test'
import assert from 'node:assert/strict'
import { MOBILE_BREAKPOINT, bindMobileQuery, isMobile } from '../src/mobile.js'
import { api } from '../src/api.js'

// api.js 的写请求会读 localStorage 里的写接口令牌；node 环境没有它，
// 这里补一个最小实现，避免每个用例都要 mock 一遍
if (typeof globalThis.localStorage === 'undefined') {
  const store = new Map()
  globalThis.localStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: (k) => store.delete(k),
  }
}

// node --test 里没有 window/matchMedia，模块必须能直接 import 而不抛错；
// 这本身就是一条契约：组件与 router 在 SSR/测试环境里也会加载它。

test('断点常量为 700，与 styles.css / index.html 的媒体查询一致', () => {
  assert.equal(MOBILE_BREAKPOINT, 700)
})

test('无 window 环境下 isMobile 初始为 false，不抛错', () => {
  assert.equal(isMobile.value, false)
})

test('bindMobileQuery 按 matches 初始化并跟随 change 事件', () => {
  const listeners = []
  const mql = {
    matches: true,
    addEventListener: (name, fn) => listeners.push(fn),
    removeEventListener: (name, fn) => {
      const i = listeners.indexOf(fn)
      if (i >= 0) listeners.splice(i, 1)
    },
  }
  const target = { value: false }
  const off = bindMobileQuery(mql, target)
  assert.equal(target.value, true, '初始值必须取 matches，不能等第一次 change')

  listeners[0]({ matches: false })
  assert.equal(target.value, false)

  listeners[0]({ matches: true })
  assert.equal(target.value, true)

  off()
  assert.equal(listeners.length, 0, '解除订阅后不应残留监听器')
})

test('bindMobileQuery 兼容只有 addListener 的旧 Safari', () => {
  const added = []
  const mql = {
    matches: false,
    addListener: (fn) => added.push(fn),
    removeListener: (fn) => {
      const i = added.indexOf(fn)
      if (i >= 0) added.splice(i, 1)
    },
  }
  const target = { value: true }
  const off = bindMobileQuery(mql, target)
  assert.equal(target.value, false)
  added[0]({ matches: true })
  assert.equal(target.value, true)
  off()
  assert.equal(added.length, 0)
})

test('bindMobileQuery 传入空值返回空函数，不抛错', () => {
  assert.doesNotThrow(() => bindMobileQuery(null)())
})

test('req 失败时把 HTTP status 挂到 Error 上，便于按 409/403 分支', async () => {
  globalThis.fetch = async () => ({
    ok: false,
    status: 409,
    statusText: 'Conflict',
    headers: new Map(),
    text: async () => '{"message":"另一台设备正在观看"}',
  })
  await assert.rejects(
    () => api.acquireViewLease('g1', 'c1'),
    (e) => {
      assert.equal(e.status, 409)
      // 保留 `${status} ${statusText}` 前缀：有调用方靠 message.includes('403') 判断
      assert.match(e.message, /^409 Conflict/)
      // JSON 体里的 message 优先于整段 JSON
      assert.match(e.message, /另一台设备正在观看/)
      return true
    },
  )
})

test('非 JSON 错误体原样保留，status 同样可用', async () => {
  globalThis.fetch = async () => ({
    ok: false,
    status: 500,
    statusText: 'Internal Server Error',
    headers: new Map(),
    text: async () => 'boom',
  })
  await assert.rejects(
    () => api.runningSessions(),
    (e) => {
      assert.equal(e.status, 500)
      assert.equal(e.message, '500 Internal Server Error — boom')
      return true
    },
  )
})

test('写接口 403 的文案指向设置页，且带 status', async () => {
  globalThis.fetch = async () => ({
    ok: false,
    status: 403,
    statusText: 'Forbidden',
    headers: new Map(),
    text: async () => '',
  })
  await assert.rejects(
    () => api.startGame('g1'),
    (e) => {
      assert.equal(e.status, 403)
      assert.match(e.message, /设置/)
      return true
    },
  )
})

test('runningSessions 与租约三件套请求到约定路径', async () => {
  const calls = []
  globalThis.fetch = async (url, init) => {
    calls.push({ url, method: init.method || 'GET', body: init.body })
    return {
      ok: true,
      status: 200,
      statusText: 'OK',
      headers: new Map(),
      json: async () => [],
    }
  }

  await api.runningSessions()
  await api.acquireViewLease('g 1', 'c1')
  await api.refreshViewLease('g1', 'c1')
  await api.releaseViewLease('g1', 'c1')

  assert.equal(calls[0].url, '/api/sessions/running')
  assert.equal(calls[0].method, 'GET')

  assert.equal(calls[1].url, '/api/games/g%201/view/lease')
  assert.equal(calls[1].method, 'POST')
  assert.deepEqual(JSON.parse(calls[1].body), { clientId: 'c1' })

  assert.equal(calls[2].url, '/api/games/g1/view/lease/refresh')
  assert.equal(calls[2].method, 'POST')

  assert.equal(calls[3].url, '/api/games/g1/view/lease')
  assert.equal(calls[3].method, 'DELETE')
  assert.deepEqual(JSON.parse(calls[3].body), { clientId: 'c1' })
})
