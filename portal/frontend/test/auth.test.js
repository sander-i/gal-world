// SPDX-License-Identifier: MIT
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { migrateStorage, setStorageAccount, storageKey } from '../src/legacy-storage.js'
import { readTouchpadEnabled, writeTouchpadEnabled } from '../src/play-mobile.js'
import { auth, bootstrapAdmin, login, logout, loginGuard, initAuth, manageUsers, authRequest, sessionFetch, safeNext } from '../src/auth.js'

const user = { username: 'player', role: 'USER' }
const response = (status, data = {}) => ({ status, ok: status < 400, json: async () => data })
const src = file => readFileSync(new URL('../src/' + file, import.meta.url), 'utf8')

test('personal browser preferences never migrate from a previous account', async () => {
  const values = new Map([['galworld.locale', 'en']])
  const storage = {
    getItem: k => values.get(k) ?? null,
    setItem: (k, v) => values.set(k, v),
    removeItem: k => values.delete(k),
  }
  const old = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  Object.defineProperty(globalThis, 'localStorage', { value: storage, configurable: true })
  try {
    setStorageAccount('usr_A')
    storage.setItem(storageKey('moeshelf.locale'), 'ja')
    writeTouchpadEnabled(storage, true)
    setStorageAccount('usr_B')
    assert.equal(migrateStorage('moeshelf.locale', 'galworld.locale'), null)
    assert.equal(readTouchpadEnabled(storage), false)
    setStorageAccount('usr_A')
    assert.equal(readTouchpadEnabled(storage), true)
    assert.equal(migrateStorage('moeshelf.locale', 'galworld.locale'), 'ja')
    setStorageAccount(null)
    assert.equal(migrateStorage('moeshelf.locale', 'galworld.locale'), 'en')
  } finally {
    setStorageAccount(null)
    if (old) Object.defineProperty(globalThis, 'localStorage', old)
    else delete globalThis.localStorage
  }
})

test('user management protects the bootstrap account independently of its list position', () => {
  const users = src('components/AuthUsers.vue')
  assert.match(users, /:disabled="busy \|\| \(user.initialAdmin && user.enabled\)"/)
  assert.match(users, /danger" :disabled="busy \|\| user.initialAdmin"/)
})

test('startup checks status and restores remembered session before guarding routes', async () => {
  const calls = []
  globalThis.fetch = async (url) => {
    calls.push(url)
    if (url.endsWith('status')) return response(200, { user: null, enforcing: true, running: true })
    return response(200, { user })
  }
  await initAuth()
  assert.equal(calls.at(-1), '/api/auth/refresh')
  assert.equal(auth.user.username, 'player')
  assert.equal(loginGuard({ name: 'login' }).path, '/')
  assert.equal(loginGuard({ name: 'library' }), true)
})

test('login guard preserves local next paths only', () => {
  auth.enforcing = true
  auth.user = null
  assert.equal(loginGuard({ name: 'games', fullPath: '/games?tag=abc' }).query.next, '/games?tag=abc')
  for (const path of ['//elsewhere', '/\\elsewhere', 'https://example.org', '/login', '/\n/elsewhere', ['/test']]) {
    assert.equal(safeNext(path), '/')
  }
  auth.enforcing = false
  assert.equal(loginGuard({ name: 'games' }), true)
  assert.equal(loginGuard({ name: 'login' }).path, '/')
})

test('login, logout and user management use cookies and CSRF', async () => {
  const calls = []
  globalThis.fetch = async (url, init) => {
    calls.push({ url, init })
    return response(200, { user })
  }
  await login({ username: 'player', password: 'temporary', remember: true })
  assert.equal(auth.user.username, 'player')
  await manageUsers('PATCH', 'usr_example', { enabled: false })
  await logout()
  assert.equal(auth.user, null)
  assert.equal(calls[1].url, '/api/admin/auth/users/usr_example')
  assert.equal(calls[1].init.method, 'PATCH')
  for (const { init } of calls) {
    assert.equal(init.credentials, 'same-origin')
    assert.equal(init.headers['X-MoeShelf-CSRF'], '1')
    assert.ok(!init.headers.Cookie)
  }
})

test('concurrent 401 responses share a single rotation and retry writes once', async () => {
  let rotations = 0
  let writes = 0
  globalThis.fetch = async (url, init) => {
    if (url.endsWith('refresh')) {
      rotations++
      return response(200, { user })
    }
    if (url.endsWith('status')) return response(200, { user: null })
    assert.equal(init.headers['X-MoeShelf-CSRF'], '1')
    writes++
    return response(rotations ? 200 : 401)
  }
  const call = () => sessionFetch('/api/games', { method: 'POST' })
  const results = await Promise.all([call(), call()])
  assert.ok(results.every(r => r.ok))
  assert.equal(rotations, 1)
  assert.equal(writes, 4)
})

test('refresh failure clears local identity, avoiding retry loops', async () => {
  let calls = 0
  globalThis.fetch = async () => { calls++; return response(401) }
  await sessionFetch('/api/games')
  assert.equal(auth.user, null)
  assert.ok(calls <= 3)
})

test('first administrator setup sends the deployment token only to bootstrap and returns to sign-in', async () => {
  Object.assign(auth, { enforcing: true, running: true, needsBootstrap: true, user: null })
  const calls = []
  globalThis.fetch = async (url, init) => {
    calls.push({ url, init })
    return response(200, { username: 'owner', role: 'ADMIN' })
  }
  await bootstrapAdmin({ username: 'owner', password: 'temporary', remember: true }, 'deploy')
  assert.equal(calls.length, 1)
  assert.equal(calls[0].url, '/api/auth/bootstrap')
  assert.equal(calls[0].init.method, 'POST')
  assert.equal(calls[0].init.headers['X-MoeShelf-Deploy-Token'], 'deploy')
  assert.deepEqual(JSON.parse(calls[0].init.body), { username: 'owner', password: 'temporary' })
  assert.equal(auth.needsBootstrap, false)
  assert.equal(auth.user, null)
  assert.equal(loginGuard({ name: 'login' }), true)
  await login({ username: 'owner', password: 'temporary' })
  assert.equal(calls[1].init.headers['X-MoeShelf-Deploy-Token'], undefined)
})

test('failed setup stays on the form unless another administrator initialized it', async () => {
  auth.needsBootstrap = true
  globalThis.fetch = async () => response(403)
  await assert.rejects(bootstrapAdmin({}, 'bad-token'), { status: 403 })
  assert.equal(auth.needsBootstrap, true)
  globalThis.fetch = async url => url.endsWith('/status') ? response(200, { needsBootstrap: false }) : response(409)
  await assert.rejects(bootstrapAdmin({}, 'deploy'), { status: 409 })
  assert.equal(auth.needsBootstrap, false)
})

test('login shows only the setup or sign-in form, never module management', () => {
  const view = src('views/LoginView.vue')
  assert.doesNotMatch(view, /AuthModulePanel|<details|使用部署令牌管理登录模块|register|注册/)
  assert.match(view, /v-else-if="auth\.needsBootstrap"[\s\S]*autocomplete="new-password"[\s\S]*<section v-else [\s\S]*autocomplete="current-password"/)
  assert.doesNotMatch(view.split('<section v-else class="panel">').at(-1), /部署令牌|初始化管理员/)
})

test('uninstall challenge is passed through and UI gates destructive actions', async () => {
  globalThis.fetch = async () => response(409, { confirmToken: 'challenge' })
  await assert.rejects(() => authRequest('/api/admin/auth-module/uninstall', 'POST', {}, 'deploy'),
    { status: 409, confirmToken: 'challenge' })
  const panel = src('components/AuthModulePanel.vue')
  assert.match(panel, /!info.value.supported/)
  assert.match(panel, /confirmToken: e.confirmToken/)
  assert.doesNotMatch(panel, /bootstrap|初始化管理员/)
  assert.match(panel, /perform\('install'\)/)
  assert.match(panel, /perform\('uninstall'\)/)
  assert.match(panel, /auth\.running && !auth\.user\) requireLogin\(\)/)
  assert.match(panel, /setInterval\(\(\) => inspect/)
  assert.match(src('views/AdminView.vue'), /auth.user\?\.role === 'ADMIN'/)
  assert.match(src('views/AdminView.vue'), /<template v-else>\s*<AuthModulePanel :deploy-token="token\.trim\(\)"/)
  assert.match(src('components/AuthUsers.vue'), /await confirmAction\(question\)/)
})

test('module install panel supports remote, designated local, supplied path and overwrite refresh', () => {
  const panel = src('components/AuthModulePanel.vue')
  assert.match(panel, /value="remote"/)
  assert.match(panel, /value="local"/)
  assert.match(panel, /value="path"/)
  assert.match(panel, /packagePath/)
  assert.match(panel, /overwrite/)
  assert.match(panel, /details\.value = await authRequest\(path, 'GET'/)
  assert.match(panel, /@click="refresh"/)
  assert.match(panel, /path \+ '\/refresh'/)
  assert.match(panel, /info\.installed && overwrite/)
})
