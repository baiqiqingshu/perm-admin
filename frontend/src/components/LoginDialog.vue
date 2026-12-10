<template>
  <el-dialog
    :model-value="loginDialog.visible"
    width="400px"
    append-to-body
    :close-on-click-modal="false"
    class="login-dialog"
    @update:model-value="onVisibleChange"
    @open="onOpen"
    @opened="onOpened"
  >
    <template #header>
      <div class="dlg-head">
        <span class="dlg-title">登录</span>
        <div class="dlg-desc muted">新增 / 删除权限需先登录；查询无需登录</div>
      </div>
    </template>

    <el-form label-position="top" class="login-form" @submit.prevent>
      <el-form-item label="用户名">
        <el-input
          ref="userEl"
          v-model="form.username"
          autocomplete="username"
          placeholder="请输入用户名"
          @keyup.enter="onSubmit"
        >
          <template #prefix>
            <el-icon class="input-prefix-icon"><User /></el-icon>
          </template>
        </el-input>
      </el-form-item>
      <el-form-item label="密码">
        <el-input
          ref="pwdEl"
          v-model="form.password"
          type="password"
          show-password
          autocomplete="current-password"
          placeholder="请输入密码"
          @keyup.enter="onSubmit"
        >
          <template #prefix>
            <el-icon class="input-prefix-icon"><Lock /></el-icon>
          </template>
        </el-input>
      </el-form-item>
      <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon class="login-error" />
    </el-form>

    <template #footer>
      <div class="dlg-footer">
        <el-button :disabled="submitting" @click="onVisibleChange(false)">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="onSubmit">登录</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup>
import { reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { loginDialog, closeLoginDialog, login } from '../store/auth'
import { extractErrorMessage } from '../api'

const form = reactive({ username: '', password: '' })
const submitting = ref(false)
const error = ref('')
const userEl = ref()
const pwdEl = ref()

function onOpen() {
  form.password = ''
  error.value = ''
}

function onOpened() {
  const el = form.username ? pwdEl.value : userEl.value
  el?.focus()
}

function onVisibleChange(v) {
  if (!v && !submitting.value) closeLoginDialog(false)
}

async function onSubmit() {
  if (submitting.value) return
  const username = form.username.trim()
  if (!username || !form.password) {
    error.value = '请输入用户名和密码'
    return
  }
  submitting.value = true
  error.value = ''
  try {
    const user = await login(username, form.password)
    ElMessage.success(`已登录：${user.username}`)
    closeLoginDialog(true)
  } catch (e) {
    error.value = extractErrorMessage(e)
    form.password = ''
    pwdEl.value?.focus()
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.dlg-head {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding-right: 40px;
}
.dlg-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--ink-900);
}
.input-prefix-icon {
  color: var(--ink-400);
}
.login-error {
  margin-top: 2px;
}
.dlg-footer {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
}
.dlg-footer .el-button + .el-button {
  margin-left: 0;
}
</style>
