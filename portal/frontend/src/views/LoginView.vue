<script setup>
import { ref } from 'vue'
import { useRoute } from 'vue-router'
import { ADMIN_TOKEN_KEY, auth, bootstrapAdmin, login, safeNext } from '../auth.js'
import { t } from '../i18n.js'

const route = useRoute()
const username = ref('')
const password = ref('')
const confirmation = ref('')
const token = ref('')
const remember = ref(false)
const busy = ref(false)
const error = ref('')

// Only first-time setup can consume the token used to enable the module.
// A subsequent sign-in must never inherit an unlocked admin page.
const setupToken = ref('')
try {
  if (auth.running && auth.needsBootstrap) setupToken.value = sessionStorage.getItem(ADMIN_TOKEN_KEY) || ''
  sessionStorage.removeItem(ADMIN_TOKEN_KEY)
} catch { /* Storage may be disabled. The operator can enter the token manually. */ }

async function submit() {
  if (busy.value || !auth.running) return
  const setup = auth.needsBootstrap
  if (setup && password.value !== confirmation.value) {
    error.value = t('两次输入的密码不一致')
    return
  }
  busy.value = true
  error.value = ''
  try {
    const credentials = { username: username.value, password: password.value }
    if (setup) {
      await bootstrapAdmin(credentials, setupToken.value || token.value.trim())
      return
    }
    await login({ ...credentials, remember: remember.value })
    // Re-enter through startup so the authenticated locale and feature flags are loaded.
    location.replace(safeNext(route.query.next))
  } catch (e) {
    error.value = e.message
    if (setup && e.status === 403) setupToken.value = ''
  } finally {
    if (!auth.needsBootstrap) setupToken.value = ''
    token.value = ''
    password.value = ''
    confirmation.value = ''
    busy.value = false
  }
}
</script>

<template>
  <main class="login-shell">
    <div class="brand">{{ t('MoeShelf') }}</div>
    <section v-if="!auth.running" class="panel">
      <p role="alert">{{ t('登录模块不可用') }}</p>
      <button class="btn" @click="$router.go(0)">{{ t('重试') }}</button>
    </section>
    <section v-else-if="auth.needsBootstrap" class="panel">
      <div class="panel-head"><h2>{{ t('初始化管理员') }}</h2></div>
      <form class="login-form" @submit.prevent="submit">
        <label v-if="!setupToken" class="field">{{ t('部署令牌') }}
          <input v-model="token" class="input" type="password" autocomplete="off" required />
        </label>
        <label class="field">{{ t('用户名') }}
          <input v-model.trim="username" class="input" autocomplete="username" required
                 minlength="3" maxlength="32" pattern="[a-zA-Z0-9_\-]{3,32}" />
          <span class="muted-sm">{{ t('用户名限 3–32 位英文字母、数字、下划线或连字符') }}</span>
        </label>
        <label class="field">{{ t('新密码') }}
          <input v-model="password" class="input" type="password" autocomplete="new-password" minlength="8" required />
          <span class="muted-sm">{{ t('密码至少 8 个字符，最多 72 个 UTF-8 字节') }}</span>
        </label>
        <label class="field">{{ t('确认密码') }}
          <input v-model="confirmation" class="input" type="password" autocomplete="new-password" minlength="8" required />
        </label>
        <p v-if="error" role="alert">{{ error }}</p>
        <button class="btn primary" :disabled="busy">{{ t('初始化管理员') }}</button>
      </form>
    </section>
    <section v-else class="panel">
      <div class="panel-head"><h2>{{ t('登录') }}</h2></div>
      <form class="login-form" @submit.prevent="submit">
        <label class="field">{{ t('用户名') }}
          <input v-model.trim="username" class="input" autocomplete="username" required maxlength="32" />
        </label>
        <label class="field">{{ t('密码') }}
          <input v-model="password" class="input" type="password" autocomplete="current-password" required />
        </label>
        <label><input type="checkbox" v-model="remember" /> {{ t('记住我 30 天') }}</label>
        <p v-if="error" role="alert">{{ error }}</p>
        <button class="btn primary" :disabled="busy">{{ t('登录') }}</button>
      </form>
    </section>
  </main>
</template>

<style scoped>
.login-shell { width: min(440px, 92vw); margin: 10vh auto; display: grid; gap: 20px; }
.login-shell .panel, .login-form .field { margin: 0; }
.login-form { display: grid; gap: 16px; }
.login-form .input { flex: none; }
.login-shell .brand { text-align: center; }
[role=alert] { color: var(--err); }
</style>
