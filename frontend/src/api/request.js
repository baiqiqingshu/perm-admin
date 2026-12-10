import axios from 'axios'
import { ElMessage } from 'element-plus'

export const TOKEN_KEY = 'perm-admin-token'

const request = axios.create({
  baseURL: '/api',
  timeout: 60000
})

// 401 时的状态回写钩子由 store/auth.js 注册（避免 api <-> store 循环依赖）
let unauthorizedHandler = null
export function setUnauthorizedHandler(fn) {
  unauthorizedHandler = fn
}

/** 从 axios 错误中提取可读信息（与拦截器提示口径一致） */
export function extractErrorMessage(error) {
  const data = error?.response?.data
  if (data) {
    if (typeof data === 'string') return data
    return data.error || data.message || JSON.stringify(data)
  }
  return error?.message || '请求失败'
}

request.interceptors.request.use((config) => {
  const token = localStorage.getItem(TOKEN_KEY)
  if (token) config.headers.Authorization = `Bearer ${token}`
  return config
})

request.interceptors.response.use(
  (response) => response.data,
  (error) => {
    // 登录请求自身的 401（账号/密码错）由登录框就地展示，不当作会话过期
    const expired =
      error.response?.status === 401 && !String(error.config?.url || '').startsWith('/auth/login')
    if (expired) unauthorizedHandler?.()
    // silentError：调用方自行接管错误展示（如执行结果弹窗），不再弹 toast
    if (!error.config?.silentError) {
      // 仅在请求确实带着 token 时才提示"过期"，否则沿用后端的"请先登录"
      const hadToken = !!error.config?.headers?.Authorization
      ElMessage.error(expired && hadToken ? '登录已过期，请重新登录' : extractErrorMessage(error))
    }
    return Promise.reject(error)
  }
)

export default request
