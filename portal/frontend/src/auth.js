// SPDX-License-Identifier: MIT
import { reactive } from 'vue'
import { storageAccount } from './legacy-storage.js'
import { currentLocale, t } from './i18n.js'

export const auth = reactive({
  enabled: false, enforcing: false, running: false, needsBootstrap: false,
  supported: false, user: null, installed: false,
})
export const ADMIN_TOKEN_KEY = 'moeshelf.adminToken'
let startup
let refreshing

export async function authRequest(path, method = 'GET', data, deployToken) {
  const headers = { 'X-MoeShelf-Locale': currentLocale() }
  if (method !== 'GET') {
    headers['X-MoeShelf-CSRF'] = '1'
    headers['Content-Type'] = 'application/json'
  }
  if (deployToken) headers['X-MoeShelf-Deploy-Token'] = deployToken
  const res = await fetch(path, {
    method, headers, credentials: 'same-origin', cache: 'no-store',
    body: data == null ? undefined : JSON.stringify(data),
  })
  const result = await res.json().catch(() => null)
  if (!res.ok) {
    const error = new Error(result?.message || t('登录模块请求失败'))
    error.status = res.status
    error.confirmToken = result?.confirmToken
    throw error
  }
  return result
}

export async function readStatus() {
  const status = await authRequest('/api/auth/status')
  Object.assign(auth, status)
  return status
}

async function refreshOnce() {
  // A second tab might already have rotated the cookie while we waited.
  if (globalThis.navigator?.locks && (await readStatus()).user) return true
  const { user } = await authRequest('/api/auth/refresh', 'POST')
  auth.user = user
  return true
}

export function refreshSession() {
  if (!refreshing) {
    const locks = globalThis.navigator?.locks
    refreshing = (locks ? locks.request('moeshelf-refresh', refreshOnce) : refreshOnce())
      .catch(() => { auth.user = null; return false })
      .finally(() => { refreshing = null })
  }
  return refreshing
}

export function initAuth() {
  if (!startup) {
    startup = readStatus().then(async (status) => {
      if (status.enforcing && status.running && !status.user && !status.needsBootstrap) await refreshSession()
    }).catch(() => {
      Object.assign(auth, { enabled: true, enforcing: true, running: false, user: null })
    })
  }
  return startup
}

export function safeNext(next) {
  return typeof next === 'string' && /^\/(?![\/\\])/.test(next) && !/[\t\r\n]/.test(next) && !next.startsWith('/login') ? next : '/'
}

export function loginGuard(to) {
  if (to.name === 'login') return auth.enforcing && !auth.user ? true : { path: '/', replace: true }
  if (auth.enforcing && !auth.user) return { name: 'login', query: { next: safeNext(to.fullPath) }, replace: true }
  return true
}

export function requireLogin() {
  auth.user = null
  if (typeof location !== 'undefined' && location.pathname !== '/login') {
    const next = encodeURIComponent(location.pathname + location.search + location.hash)
    location.replace('/login?next=' + next)
  }
}

export async function login(credentials) {
  const { user } = await authRequest('/api/auth/login', 'POST', credentials)
  auth.user = user
}

export async function bootstrapAdmin({ username, password }, deployToken) {
  try {
    await authRequest('/api/auth/bootstrap', 'POST', { username, password }, deployToken)
    auth.needsBootstrap = false
  } catch (e) {
    // Another tab may have initialized the only first administrator.
    if (e.status === 409) await readStatus()
    throw e
  }
}

export async function logout() {
  await authRequest('/api/auth/logout', 'POST')
  auth.user = null
  globalThis.sessionStorage?.removeItem(ADMIN_TOKEN_KEY)
}

export async function sessionFetch(input, options) {
  const init = { ...options, headers: { ...options?.headers } }
  if (storageAccount()) init.headers['X-MoeShelf-User'] = storageAccount()
  if (!['GET', 'HEAD'].includes((init.method || 'GET').toUpperCase())) init.headers['X-MoeShelf-CSRF'] = '1'
  let res = await fetch(input, init)
  if (res.status === 401 && !input.startsWith('/api/auth/')) {
    if (await refreshSession()) res = await fetch(input, init)
    if (res.status === 401) requireLogin()
  }
  if (res.status === 503 && res.headers?.get?.('X-MoeShelf-Auth') === 'unavailable') requireLogin()
  return res
}

export async function manageUsers(method = 'GET', id = '', data) {
  const path = '/api/admin/auth/users' + (id ? '/' + encodeURIComponent(id) : '')
  try {
    return await authRequest(path, method, data)
  } catch (e) {
    if (e.status !== 401) throw e
    if (await refreshSession()) return authRequest(path, method, data)
    requireLogin()
    throw e
  }
}
