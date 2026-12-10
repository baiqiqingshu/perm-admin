import request, { extractErrorMessage } from './request'

export { extractErrorMessage }

/** 全树（含内部字段，鉴权开启时仅管理员）：仅 ConfigDrawer 使用 */
export function getConfig() {
  return request.get('/config')
}

/** 脱敏元数据树（匿名可用）：下拉/级联使用 */
export function getConfigMeta() {
  return request.get('/config/meta')
}

export function reloadConfig() {
  return request.post('/config/reload')
}

export function getAuthStatus() {
  return request.get('/auth/status', { silentError: true })
}

export function login(username, password) {
  // 错误由登录框就地展示
  return request.post('/auth/login', { username, password }, { silentError: true })
}

export function logout() {
  return request.post('/auth/logout', null, { silentError: true })
}

export function changePassword(oldPassword, newPassword) {
  // 错误由修改密码框就地展示
  return request.post('/auth/password', { oldPassword, newPassword }, { silentError: true })
}

export function queryPermissions(params) {
  return request.post('/permissions/query', params)
}

export function previewSql(payload) {
  return request.post('/sql/preview', payload)
}

export function executeSql(payload) {
  // 失败由 ExecuteResultDialog 统一展示，拦截器不再弹 toast
  return request.post('/sql/execute', payload, { silentError: true })
}
