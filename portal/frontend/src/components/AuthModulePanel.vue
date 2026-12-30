<script setup>
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'
import { ADMIN_TOKEN_KEY, auth, authRequest, readStatus, requireLogin } from '../auth.js'
import { confirmAction } from '../feedback.js'
import { t } from '../i18n.js'

const props = defineProps({ deployToken: String })
const path = '/api/admin/auth-module'
const saved = ref(props.deployToken || sessionStorage.getItem(ADMIN_TOKEN_KEY) || '')
const token = ref('')
const details = ref(null)
const info = computed(() => details.value || auth)
const busy = ref(false)
const error = ref('')
const purge = ref(false)
const source = ref('local')
const packagePath = ref('')
const overwrite = ref(false)
const locked = computed(() => !info.value.supported || !details.value || busy.value || info.value.busy)
const status = computed(() => {
  if (!info.value.supported) return t('暂不支持，Linux 先行')
  if (info.value.running) return t('运行中')
  if (info.value.enabled) return t('登录模块不可用')
  return info.value.installed ? t('已安装未启用') : t('未安装')
})
const statusTone = computed(() => {
  if (!info.value.supported) return 'warn'
  if (info.value.running) return 'ok'
  if (info.value.enabled) return 'err'
  return 'idle'
})
let timer
let generation = 0
async function inspect() {
  const current = ++generation
  const data = await authRequest(path, 'GET', null, saved.value)
  if (current === generation) details.value = data
}
async function refresh() {
  busy.value = true
  error.value = ''
  try {
    details.value = await authRequest(path + '/refresh', 'POST', {}, saved.value)
    await readStatus()
  } catch (e) { error.value = e.message }
  finally { busy.value = false }
}
async function unlock() {
  if (token.value) saved.value = token.value.trim()
  token.value = ''
  busy.value = true
  error.value = ''
  try {
    await inspect()
    if (!props.deployToken) sessionStorage.setItem(ADMIN_TOKEN_KEY, saved.value)
  } catch (e) {
    if (!props.deployToken) clearToken()
    error.value = e.message
  } finally { busy.value = false }
}
function clearToken() {
  generation++
  sessionStorage.removeItem(ADMIN_TOKEN_KEY)
  saved.value = ''
  details.value = null
  purge.value = false
}
async function perform(action) {
  if (locked.value) return
  if (action === 'disable' && !await confirmAction(t('禁用后将恢复原有写令牌模式，所有登录会话失效。'))) return
  const removing = action === 'uninstall'
  if (removing && !await confirmAction(t('确认卸载登录模块？'))) return
  if (action === 'install' && source.value === 'path' && !packagePath.value.trim()) {
    error.value = t('请填写服务器上可读取的 .tar.gz 安装包绝对路径')
    return
  }
  busy.value = true
  error.value = ''
  timer = setInterval(() => inspect().catch(() => {}), 700)
  const body = action === 'install'
    ? { source: source.value, packagePath: source.value === 'path' ? packagePath.value.trim() : null, overwrite: overwrite.value }
    : { purge: removing && purge.value }
  try {
    try { details.value = await authRequest(path + '/' + action, 'POST', body, saved.value) }
    catch (e) {
      if (!removing || e.status !== 409 || !e.confirmToken) throw e
      const question = body.purge ? t('永久删除账号和会话数据？此操作无法撤销。') : t('再次确认卸载并保留账号数据？')
      if (!await confirmAction(question)) return
      details.value = await authRequest(path + '/' + action, 'POST', { ...body, confirmToken: e.confirmToken }, saved.value)
    }
    purge.value = false
    overwrite.value = false
    await readStatus()
    if (auth.enforcing && auth.running && !auth.user) requireLogin()
  } catch (e) {
    error.value = e.message
  } finally {
    clearInterval(timer)
    try {
      // Always fetch after the operation. This is intentional because install/uninstall can
      // replace state.json while a previous status response is still cached in a proxy.
      details.value = await authRequest(path, 'GET', null, saved.value)
      await readStatus()
    } catch (e) { error.value ||= e.message }
    busy.value = false
  }
}
onMounted(() => { if (saved.value && auth.supported) unlock() })
onBeforeUnmount(() => { clearInterval(timer); generation++ })
</script>

<template>
  <section id="auth-module" class="panel">
    <div class="panel-head auth-head">
      <h2>{{ t('登录模块') }}</h2>
      <span class="auth-status" :class="statusTone" aria-live="polite">
        <span class="auth-dot" aria-hidden="true"></span>{{ status }}
      </span>
    </div>
    <p class="muted-sm auth-lead">{{ t('账号共享游戏库。启用后，登录会话接管写接口保护。') }}</p>

    <div v-if="details?.installed" class="auth-stats">
      <span class="auth-stat">{{ t('版本 {0}', details.version) }}</span>
      <span v-if="details?.running" class="auth-stat">{{ t('端口 {0}', details.port) }}</span>
    </div>
    <div v-if="details?.packageFile" class="package-info">
      <p>{{ t('目标版本 {0}', details.targetVersion) }} · <code>{{ details.packageFile }}</code></p>
      <p class="muted-sm">{{ t('指定路径') }} <code>{{ details.packagePath }}</code></p>
      <p class="muted-sm" :class="{ 'package-ready': details.offlinePackage }">
        {{ details.offlinePackage ? t('本地安装包已就绪') : t('未发现本地安装包') }}
      </p>
    </div>

    <form v-if="!deployToken && info.supported" class="token-row" @submit.prevent="unlock">
      <label class="token-field">
        <span>{{ t('部署令牌') }}</span>
        <input type="password" class="input" v-model="token" :disabled="busy"
               :aria-label="t('部署令牌')" autocomplete="off" :placeholder="details ? t('已配置') : t('部署令牌')" />
      </label>
      <button class="btn primary sm" :disabled="busy || (!token.trim() && !saved)">{{ t('验证并保存') }}</button>
      <button class="btn" type="button" :disabled="busy || !saved" @click="clearToken">{{ t('清除') }}</button>
    </form>

    <div v-if="info.supported" class="package-controls">
      <label>{{ t('安装来源') }}
        <select class="input" v-model="source" :disabled="busy">
          <option value="remote">{{ t('远程发布源') }}</option>
          <option value="local">{{ t('指定路径') }}</option>
          <option value="path">{{ t('提供包路径') }}</option>
        </select>
      </label>
      <label v-if="source === 'path'" class="path-field">{{ t('服务器上的包路径') }}
        <input class="input" v-model.trim="packagePath" :placeholder="t('绝对路径，例如 /tmp/moeshelf-auth.tar.gz')" :disabled="busy" />
      </label>
      <label v-if="info.installed" class="overwrite-toggle">
        <input type="checkbox" v-model="overwrite" :disabled="busy" />
        {{ t('覆盖安装') }}
      </label>
    </div>

    <div v-if="info.supported" class="module-actions">
      <div class="auth-action-row">
        <button v-if="!info.installed" class="btn primary sm" :disabled="locked" @click="perform('install')">{{ t('安装') }}</button>
        <button v-if="info.installed && !info.running" class="btn primary sm" :disabled="locked" @click="perform('enable')">
          {{ info.enabled ? t('重试') : t('启用') }}
        </button>
        <button v-if="info.enabled" class="btn" :disabled="locked" @click="perform('disable')">{{ t('禁用') }}</button>
        <button v-if="info.installed && overwrite" class="btn" :disabled="locked" @click="perform('install')">{{ t('覆盖安装') }}</button>
        <button class="btn" :disabled="busy" @click="refresh">{{ t('刷新状态') }}</button>
        <button v-if="deployToken && !details" class="btn" :disabled="busy" @click="unlock">{{ t('重试') }}</button>
      </div>
      <div v-if="info.installed || info.enabled" class="auth-danger">
        <button class="btn danger" :disabled="locked" @click="perform('uninstall')">{{ t('卸载') }}</button>
        <label class="danger-check">
          <input type="checkbox" :disabled="locked" v-model="purge" /> {{ t('同时清除账号数据') }}
        </label>
      </div>
    </div>

    <p v-if="busy" class="auth-busy" role="status">
      <span class="auth-dot" aria-hidden="true"></span>{{ t('登录模块操作进行中') }}
    </p>
    <pre v-if="details?.logs?.length" class="auth-log" role="log">{{ details.logs.slice(-12).join('\n') }}</pre>
    <p v-if="error" class="auth-error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped>
.auth-head { align-items: center; flex-wrap: wrap; row-gap: 8px; }
.auth-status {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 10px;
  border: 1px solid var(--line);
  border-radius: 999px;
  background: var(--surface-2);
  color: var(--muted);
  font-size: 12px;
  line-height: 1.7;
  white-space: nowrap;
}
.auth-status.ok { color: var(--ok); background: var(--ok-soft); border-color: var(--ok-line); }
.auth-status.err { color: var(--err); background: var(--err-soft); border-color: var(--err-line); }
.auth-status.warn { color: var(--warn); background: var(--warn-soft); border-color: var(--warn-line); }
.auth-dot { flex: none; width: 6px; height: 6px; border-radius: 50%; background: currentColor; }
.auth-lead { margin: 0 0 14px; }

.auth-stats { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 14px; }
.auth-stat {
  padding: 3px 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface-2);
  color: var(--text-dim);
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
}

.package-info {
  display: grid;
  gap: 4px;
  margin: 0 0 14px;
  padding: 10px 12px;
  border: 1px solid var(--line);
  border-radius: var(--r-ctl);
  background: var(--surface-3);
}
.package-info p { margin: 0; font-size: 12.5px; }
.package-info .package-ready { color: var(--ok); }
.package-info code {
  padding: 1px 5px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--surface-2);
  color: var(--text-dim);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  overflow-wrap: anywhere;
}

.token-row { display: flex; flex-wrap: wrap; align-items: end; gap: 10px; margin: 0 0 14px; }
.token-field {
  display: flex;
  flex: 1 1 220px;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
  color: var(--muted);
  font-size: 12.5px;
}
.token-field .input { flex: none; width: 100%; }

.package-controls {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 10px 12px;
  align-items: end;
  margin: 0 0 14px;
  padding: 12px;
  border: 1px solid var(--line);
  border-radius: var(--r-ctl);
  background: var(--surface-3);
}
.package-controls label {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
  color: var(--muted);
  font-size: 12.5px;
}
.package-controls .input { flex: none; width: 100%; }
.package-controls .path-field { grid-column: 1 / -1; }
.package-controls .overwrite-toggle {
  flex-direction: row;
  align-items: center;
  align-self: end;
  min-height: var(--ctl-h-md);
  gap: 8px;
  color: var(--text-dim);
  font-size: 13px;
}
.package-controls input[type="checkbox"],
.danger-check input[type="checkbox"] { margin: 0; accent-color: var(--accent); }
.danger-check input[type="checkbox"] { accent-color: var(--err); }

.module-actions { display: flex; flex-direction: column; gap: 14px; }
.auth-action-row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.auth-danger {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  padding-top: 14px;
  border-top: 1px solid var(--err-line);
}
.danger-check {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: var(--err);
  font-size: 12.5px;
  cursor: pointer;
}

.auth-busy {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin: 14px 0 0;
  color: var(--accent);
  font-size: 13px;
}
.auth-busy .auth-dot { animation: auth-pulse 1.2s ease-in-out infinite; }
@keyframes auth-pulse { 50% { opacity: .35; } }
@media (prefers-reduced-motion: reduce) { .auth-busy .auth-dot { animation: none; } }

.auth-log {
  margin: 14px 0 0;
  padding: 12px;
  max-height: 14em;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  border: 1px solid var(--line);
  border-radius: var(--r-ctl);
  background: var(--surface-deep);
  color: var(--muted);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  line-height: 1.6;
}
.auth-error {
  margin: 14px 0 0;
  padding: 8px 12px;
  border: 1px solid var(--err-line);
  border-radius: var(--r-ctl);
  background: var(--err-soft);
  color: var(--err);
  font-size: 13px;
}
</style>
