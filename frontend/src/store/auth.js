import { reactive } from 'vue'
import {
  getAuthStatus,
  login as apiLogin,
  logout as apiLogout,
  changePassword as apiChangePassword
} from '../api'
import { TOKEN_KEY, setUnauthorizedHandler } from '../api/request'
import { eachTable } from './config'

/**
 * 全局鉴权状态。enabled=false（后端未配置 accounts.json）时一切按旧版行为：无登录、全部可操作。
 * user：{ username, admin, projects, environments, scopes }，三个限制数组为空 = 不限制。
 */
export const authState = reactive({
  enabled: false,
  loggedIn: false,
  loaded: false,
  user: null
})

/** 全局唯一登录框的显隐（由 LoginDialog 绑定） */
export const loginDialog = reactive({ visible: false })
let pendingLogin = null

const arr = (v) => (Array.isArray(v) ? v : [])

function normalizeUser(u) {
  return {
    username: u?.username || '',
    admin: !!u?.admin,
    projects: arr(u?.projects),
    environments: arr(u?.environments),
    scopes: arr(u?.scopes)
  }
}

function applyUser(user) {
  authState.enabled = true
  authState.loggedIn = true
  authState.user = normalizeUser(user)
}

function clearSession() {
  localStorage.removeItem(TOKEN_KEY)
  authState.loggedIn = false
  authState.user = null
}

// 任一非登录请求返回 401（会话失效）：清 token 并回落到未登录
setUnauthorizedHandler(() => {
  authState.enabled = true
  clearSession()
})

export async function loadAuth() {
  try {
    const data = await getAuthStatus()
    authState.enabled = !!data?.enabled
    if (data?.enabled && data.loggedIn && data.user) applyUser(data.user)
    else clearSession()
  } catch {
    // 后端不可达或无该接口：保持当前状态（初始即未启用），不打扰用户
  } finally {
    authState.loaded = true
  }
}

export async function login(username, password) {
  const data = await apiLogin(username, password)
  localStorage.setItem(TOKEN_KEY, data.token)
  applyUser(data.user)
  return authState.user
}

export async function logout() {
  try {
    await apiLogout()
  } catch {
    // 无论服务端是否成功，本地都视为已退出
  }
  clearSession()
}

export function changePassword(oldPassword, newPassword) {
  return apiChangePassword(oldPassword, newPassword)
}

export const isUnauthorized = (e) => e?.response?.status === 401

/** 查看/重载配置：鉴权未启用，或已登录管理员 */
export function canEditConfig() {
  return !authState.enabled || (authState.loggedIn && !!authState.user?.admin)
}

/**
 * 写操作门禁：未启用/已登录直接 true；否则弹出全局登录框，
 * 登录成功 resolve true，取消/关闭 resolve false。并发调用共用同一个弹窗。
 */
export function requireLogin() {
  if (!authState.enabled || authState.loggedIn) return Promise.resolve(true)
  if (!pendingLogin) {
    pendingLogin = {}
    pendingLogin.promise = new Promise((resolve) => (pendingLogin.resolve = resolve))
    loginDialog.visible = true
  }
  return pendingLogin.promise
}

/** 登录框关闭（成功 ok=true；取消/关闭 ok=false） */
export function closeLoginDialog(ok = false) {
  loginDialog.visible = false
  const p = pendingLogin
  pendingLogin = null
  p?.resolve(ok)
}

/** 执行请求；若会话已失效（401）则弹登录框，登录成功后重试一次，取消则原样抛出 */
export async function callWithLogin(fn) {
  try {
    return await fn()
  } catch (e) {
    if (isUnauthorized(e) && (await requireLogin())) return fn()
    throw e
  }
}

/* ---------- 编辑范围判定（限制数组为空 = 不限；仅登录且受限账户才会收紧） ---------- */
function limitsOf(key) {
  if (!authState.enabled || !authState.loggedIn || !authState.user) return []
  return authState.user[key] || []
}

function matches(key, ...candidates) {
  const limits = limitsOf(key)
  if (!limits.length) return true
  return candidates.some(
    (c) => c !== null && c !== undefined && c !== '' && limits.some((l) => String(l) === String(c))
  )
}

/** 账户在该级（projects/environments/scopes）是否有限制 */
export function isRestricted(key) {
  return limitsOf(key).length > 0
}

export const canEditProject = (code, name) => matches('projects', code, name)
export const canEditEnvironment = (code, name) => matches('environments', code, name)
export const canEditScope = (label, value) => matches('scopes', label, value)

/** 数据范围显示名是否可编辑：label 命中，或配置树中同名选项的 value 命中 */
export function canEditScopeLabel(label) {
  if (!isRestricted('scopes') || canEditScope(label)) return true
  let ok = false
  eachTable((t) => {
    if (!ok && (t.scopes || []).some((o) => o.label === label && canEditScope(null, o.value))) ok = true
  })
  return ok
}

/** 查询结果行（含 project/projectName/environment/environmentName/scopeValue/scopeLabel）是否可编辑 */
export function canEditRow(row) {
  return (
    canEditProject(row.project, row.projectName) &&
    canEditEnvironment(row.environment, row.environmentName) &&
    canEditScope(row.scopeLabel, row.scopeValue)
  )
}
