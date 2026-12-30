<script setup>
import { auth, logout } from '../auth.js'
import { t } from '../i18n.js'
import { notify } from '../feedback.js'

async function exit() {
  try {
    await logout()
    location.replace('/login')
  } catch (e) { notify.error(e.message) }
}
</script>

<template>
  <div v-if="auth.user" class="account-menu">
    <span :title="auth.user.username">{{ auth.user.username }}</span>
    <button class="btn compact" type="button" @click="exit">{{ t('退出') }}</button>
  </div>
</template>

<style scoped>
.account-menu { display: flex; align-items: center; gap: 8px; font-size: 13px; }
.account-menu span { max-width: 9em; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.mobile-tabbar .account-menu { flex-direction: column; justify-content: center; gap: 2px; flex: 1; font-size: 11px; }
.mobile-tabbar .account-menu span { max-width: 18vw; }
</style>
