<script setup>
import { onMounted, ref } from 'vue'
import { auth, manageUsers, requireLogin } from '../auth.js'
import { confirmAction, notify } from '../feedback.js'
import { t } from '../i18n.js'

const users = ref([])
const username = ref('')
const password = ref('')
const role = ref('USER')
const resetId = ref('')
const replacement = ref('')
const busy = ref(false)

function date(value) {
  return value ? new Date(value * 1000).toLocaleString() : t('从未登录')
}
async function load() {
  try { users.value = await manageUsers() }
  catch (e) { notify.error(e.message) }
}
async function change(question, method, id, data) {
  if (busy.value || !await confirmAction(question)) return
  busy.value = true
  try {
    await manageUsers(method, id, data)
    if (id === auth.user?.id) return requireLogin()
    if (method === 'POST') {
      username.value = ''
      role.value = 'USER'
    }
    resetId.value = ''
    await load()
    notify.success(t('操作完成'))
  } catch (e) { notify.error(e.message) }
  finally {
    password.value = ''
    replacement.value = ''
    busy.value = false
  }
}
function create() {
  change(t('确认创建账号 {0}？', username.value), 'POST', '', {
    username: username.value, password: password.value, role: role.value,
  })
}
function toggleReset(id) {
  replacement.value = ''
  resetId.value = resetId.value === id ? '' : id
}
onMounted(load)
</script>

<template>
  <section id="auth-users" class="panel">
    <div class="panel-head"><h2>{{ t('用户管理') }}</h2></div>
    <form class="user-row" @submit.prevent="create">
      <input class="input" v-model.trim="username" autocomplete="username" required maxlength="32" minlength="3"
             :placeholder="t('用户名')" :aria-label="t('用户名')" />
      <input class="input" v-model="password" type="password" required minlength="8" autocomplete="new-password"
             :placeholder="t('密码')" :aria-label="t('密码')" />
      <select class="input" v-model="role" :aria-label="t('角色')">
        <option value="USER">{{ t('普通用户') }}</option>
        <option value="ADMIN">{{ t('管理员') }}</option>
      </select>
      <button class="btn" :disabled="busy">{{ t('创建账号') }}</button>
    </form>
    <p class="muted-sm">{{ t('用户名限 3–32 位英文字母、数字、下划线或连字符') }} · {{ t('密码至少 8 个字符，最多 72 个 UTF-8 字节') }}</p>
    <div class="user-list">
      <table>
        <thead><tr>
          <th>{{ t('用户名') }}</th><th>{{ t('唯一 ID') }}</th><th>{{ t('角色') }}</th>
          <th>{{ t('状态') }}</th><th>{{ t('创建时间') }}</th><th>{{ t('最近登录') }}</th><th>{{ t('操作') }}</th>
        </tr></thead>
        <tbody>
          <tr v-for="user in users" :key="user.id">
            <td>{{ user.username }} <span v-if="user.initialAdmin" class="muted-sm">{{ t('初始管理员') }}</span></td><td><code>{{ user.id }}</code></td>
            <td>{{ user.role === 'ADMIN' ? t('管理员') : t('普通用户') }}</td>
            <td>{{ user.enabled ? t('已启用') : t('已禁用') }}</td>
            <td>{{ date(user.createdAt) }}</td><td>{{ date(user.lastLogin) }}</td>
            <td>
              <div class="user-row">
                <button class="btn compact" :disabled="busy || (user.initialAdmin && user.enabled)"
                        :title="user.initialAdmin && user.enabled ? t('初始管理员不能禁用或删除') : ''"
                        @click="change(user.enabled ? t('确认禁用 {0}？', user.username) : t('确认启用 {0}？', user.username), 'PATCH', user.id, { enabled: !user.enabled })">
                  {{ user.enabled ? t('禁用') : t('启用') }}
                </button>
                <button class="btn compact" :disabled="busy" @click="toggleReset(user.id)">
                  {{ resetId === user.id ? t('取消') : t('重置密码') }}
                </button>
                <button class="btn compact danger" :disabled="busy || user.initialAdmin"
                        :title="user.initialAdmin ? t('初始管理员不能禁用或删除') : ''"
                        @click="change(t('确认删除账号 {0}？', user.username), 'DELETE', user.id)">{{ t('删除') }}</button>
              </div>
              <form v-if="resetId === user.id" class="user-row"
                    @submit.prevent="change(t('确认重置 {0} 的密码？', user.username), 'PATCH', user.id, { password: replacement })">
                <input class="input" type="password" v-model="replacement" autocomplete="new-password" minlength="8"
                       :placeholder="t('新密码')" :aria-label="t('新密码')" required />
                <button class="btn" :disabled="busy">{{ t('确认') }}</button>
              </form>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<style scoped>
.user-row { display: flex; align-items: center; gap: 8px; margin: 6px 0; }
.user-list { overflow-x: auto; }
table { width: 100%; border-collapse: collapse; text-align: left; font-size: 13px; }
td, th { padding: 10px 8px; border-bottom: 1px solid var(--line); }
th { color: var(--muted); }
</style>
