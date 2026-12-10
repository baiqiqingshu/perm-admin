<template>
  <div class="layout">
    <header class="topbar">
      <div class="topbar-inner">
        <div class="brand">
          <span class="brand-mark" aria-hidden="true">
            <el-icon :size="16"><Lock /></el-icon>
          </span>
          <div class="brand-text">
            <span class="brand-name">权限管理工具</span>
            <span class="brand-sub">Perm Admin</span>
          </div>
        </div>

        <nav class="nav" aria-label="主导航">
          <button
            v-for="item in navItems"
            :key="item.name"
            type="button"
            class="nav-item"
            :class="{ active: activeTab === item.name }"
            @click="activeTab = item.name"
          >
            <el-icon :size="15"><component :is="item.icon" /></el-icon>
            <span>{{ item.label }}</span>
          </button>
        </nav>

        <div class="actions">
          <template v-if="showConfigActions">
            <el-tooltip content="重新加载配置" placement="bottom" :show-after="300">
              <button
                type="button"
                class="icon-btn"
                :class="{ spinning: refreshing || configState.loading }"
                aria-label="重新加载配置"
                @click="onRefresh"
              >
                <el-icon :size="17"><Refresh /></el-icon>
              </button>
            </el-tooltip>
            <el-button @click="drawerVisible = true">
              <el-icon><Setting /></el-icon>&nbsp;查看配置
            </el-button>
          </template>
          <template v-if="authState.enabled">
            <el-button v-if="!authState.loggedIn" @click="requireLogin">
              <el-icon><User /></el-icon>&nbsp;登录
            </el-button>
            <el-dropdown v-else trigger="click" @command="onAccountCommand">
              <button type="button" class="account-btn" aria-label="账号菜单">
                <span class="account-avatar" aria-hidden="true">{{ userInitial }}</span>
                <span class="account-name">{{ authState.user?.username }}</span>
                <el-tag v-if="authState.user?.admin" size="small" effect="plain">管理员</el-tag>
                <el-icon :size="12" class="account-caret"><ArrowDown /></el-icon>
              </button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="password">
                    <el-icon><Key /></el-icon>修改密码
                  </el-dropdown-item>
                  <el-dropdown-item command="logout" divided>
                    <el-icon><SwitchButton /></el-icon>退出登录
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </div>
      </div>
    </header>

    <main class="main">
      <div class="main-inner">
        <PermissionQuery v-show="activeTab === 'query'" v-if="mountedTabs.query" />
        <PermissionAdd v-show="activeTab === 'add'" v-if="mountedTabs.add" />
      </div>
    </main>

    <ConfigDrawer v-model="drawerVisible" />
    <LoginDialog />
    <PasswordDialog v-model="passwordVisible" />
  </div>
</template>

<script setup>
import { reactive, ref, computed, watch, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import PermissionQuery from './views/PermissionQuery.vue'
import PermissionAdd from './views/PermissionAdd.vue'
import ConfigDrawer from './components/ConfigDrawer.vue'
import LoginDialog from './components/LoginDialog.vue'
import PasswordDialog from './components/PasswordDialog.vue'
import { configState, loadConfig } from './store/config'
import { authState, loadAuth, logout, requireLogin, canEditConfig } from './store/auth'
import { reloadConfig } from './api'

const activeTab = ref('query')
const drawerVisible = ref(false)
const passwordVisible = ref(false)
const refreshing = ref(false)
const mountedTabs = reactive({ query: true, add: false })

// 鉴权状态未加载完成前不渲染配置入口，避免开启鉴权时管理员按钮一闪而过
const showConfigActions = computed(() => authState.loaded && canEditConfig())
const userInitial = computed(() => (authState.user?.username || '?').slice(0, 1).toUpperCase())

const navItems = [
  { name: 'query', label: '权限查询', icon: 'Search' },
  { name: 'add', label: '新增权限', icon: 'CirclePlus' }
]

watch(activeTab, (tab) => {
  mountedTabs[tab] = true
})

// 退出登录/会话失效后不再具备查看配置权限：关闭已打开的配置抽屉
watch(
  () => canEditConfig(),
  (ok) => {
    if (!ok) drawerVisible.value = false
  }
)

onMounted(async () => {
  await loadAuth()
  loadConfig()
})

async function onRefresh() {
  if (refreshing.value) return
  refreshing.value = true
  try {
    await reloadConfig()
    // 账户文件随 reload 一并重载，同步刷新当前账户的权限范围
    await Promise.all([loadConfig(true), loadAuth()])
    ElMessage.success('配置已重载')
  } finally {
    refreshing.value = false
  }
}

async function onAccountCommand(cmd) {
  if (cmd === 'password') {
    passwordVisible.value = true
  } else if (cmd === 'logout') {
    await logout()
    ElMessage.success('已退出登录')
  }
}
</script>

<style scoped>
.layout {
  min-height: 100%;
  display: flex;
  flex-direction: column;
  --layout-content-max: 1680px;
  --layout-gutter: clamp(16px, 2.5vw, 32px);
  --layout-shell-max: calc(var(--layout-content-max) + var(--layout-gutter) + var(--layout-gutter));
}

/* 磨砂玻璃顶栏 */
.topbar {
  position: sticky;
  top: 0;
  z-index: 100;
  background: rgba(255, 255, 255, 0.78);
  backdrop-filter: saturate(160%) blur(14px);
  -webkit-backdrop-filter: saturate(160%) blur(14px);
  border-bottom: 1px solid rgba(216, 222, 232, 0.7);
}
.topbar-inner {
  width: 100%;
  max-width: var(--layout-shell-max);
  box-sizing: border-box;
  margin: 0 auto;
  padding: 0 var(--layout-gutter);
  height: 60px;
  display: flex;
  align-items: center;
  gap: 24px;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}
.brand-mark {
  width: 32px;
  height: 32px;
  border-radius: 9px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: #fff;
  /* 品牌区允许渐变 */
  background: linear-gradient(135deg, #6366f1 0%, #4338ca 100%);
  box-shadow: 0 4px 10px -4px rgba(79, 70, 229, 0.55),
    inset 0 1px 0 rgba(255, 255, 255, 0.22);
}
.brand-text {
  display: flex;
  flex-direction: column;
  line-height: 1.25;
}
.brand-name {
  font-size: 15px;
  font-weight: 600;
  color: var(--ink-900);
  letter-spacing: 0.01em;
}
.brand-sub {
  font-size: 11px;
  color: var(--ink-500);
  letter-spacing: 0.04em;
}

/* 分段导航 */
.nav {
  display: flex;
  align-items: center;
  gap: 2px;
  background: rgba(237, 240, 246, 0.85);
  border: 1px solid rgba(216, 222, 232, 0.6);
  border-radius: 10px;
  padding: 3px;
}
.nav-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: none;
  background: transparent;
  border-radius: 8px;
  padding: 6px 16px;
  font-size: 13px;
  font-weight: 500;
  font-family: inherit;
  color: var(--ink-500);
  cursor: pointer;
  transition: color var(--dur) var(--ease), background-color var(--dur) var(--ease),
    box-shadow var(--dur) var(--ease);
}
.nav-item:hover {
  color: var(--ink-900);
}
.nav-item.active {
  background: #fff;
  color: var(--brand-600);
  font-weight: 600;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.1), 0 0 0 1px rgba(216, 222, 232, 0.5);
}
.nav-item:focus-visible {
  outline: 2px solid var(--brand-600);
  outline-offset: 1px;
}

.actions {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 8px;
}
.icon-btn {
  width: 34px;
  height: 34px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: var(--radius-md);
  background: transparent;
  color: var(--ink-500);
  cursor: pointer;
  transition: background-color var(--dur) var(--ease), color var(--dur) var(--ease);
}
.icon-btn:hover {
  background: var(--el-fill-color-light);
  color: var(--ink-900);
}
.icon-btn.spinning .el-icon {
  animation: spin 0.9s linear infinite;
}
.account-btn {
  height: 34px;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  border: none;
  border-radius: var(--radius-md);
  padding: 0 10px 0 6px;
  background: transparent;
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  color: var(--ink-700);
  cursor: pointer;
  transition: background-color var(--dur) var(--ease), color var(--dur) var(--ease);
}
.account-btn:hover {
  background: var(--el-fill-color-light);
  color: var(--ink-900);
}
.account-avatar {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 600;
  color: var(--brand-700);
  background: var(--brand-50);
  border: 1px solid var(--brand-100);
}
.account-name {
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.account-caret {
  color: var(--ink-400);
}
@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

.main {
  flex: 1;
  padding: 20px 0 40px;
}
.main-inner {
  width: 100%;
  max-width: var(--layout-shell-max);
  box-sizing: border-box;
  margin: 0 auto;
  padding: 0 var(--layout-gutter);
}

@media (max-width: 720px) {
  .brand-sub {
    display: none;
  }
  .topbar-inner {
    gap: 12px;
  }
  .main {
    padding: 16px 0 32px;
  }
}

@media (max-width: 600px) {
  .topbar-inner {
    height: auto;
    min-height: 60px;
    flex-wrap: wrap;
    row-gap: 8px;
    padding-top: 8px;
    padding-bottom: 8px;
  }
  .nav {
    order: 3;
    width: 100%;
    justify-content: center;
  }
}
</style>
