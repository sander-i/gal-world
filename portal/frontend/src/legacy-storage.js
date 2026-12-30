/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

// 页面加载时固定账号。登录和退出都会整页跳转，旧标签页不会改写新账号的偏好。
let account = ''
export function setStorageAccount(id) { account = id || '' }
export function storageKey(key) { return account ? key + '.' + account : key }
export function storageAccount() { return account }

/** 读取旧版 localStorage key；新 key 不存在时复制并删除旧 key。 */
export function migrateStorage(key, legacyKey) {
  try {
    if (account) return localStorage.getItem(storageKey(key))
    if (localStorage.getItem(key) == null) {
      const old = localStorage.getItem(legacyKey)
      if (old != null) {
        localStorage.setItem(key, old)
        localStorage.removeItem(legacyKey)
      }
    }
    return localStorage.getItem(key)
  } catch {
    return null
  }
}

/** 同上，用于 sessionStorage（后台管理临时令牌）。 */
export function migrateSessionStorage(key, legacyKey) {
  try {
    if (sessionStorage.getItem(key) == null) {
      const old = sessionStorage.getItem(legacyKey)
      if (old != null) {
        sessionStorage.setItem(key, old)
        sessionStorage.removeItem(legacyKey)
      }
    }
    return sessionStorage.getItem(key)
  } catch {
    return null
  }
}
