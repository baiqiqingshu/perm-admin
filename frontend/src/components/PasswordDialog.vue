<template>
  <el-dialog
    :model-value="modelValue"
    width="420px"
    append-to-body
    destroy-on-close
    :close-on-click-modal="false"
    class="password-dialog"
    @update:model-value="onVisibleChange"
    @open="onOpen"
  >
    <template #header>
      <div class="dlg-head">
        <span class="dlg-title">修改密码</span>
        <div class="dlg-desc muted">
          仅修改当前账户<template v-if="authState.user"> {{ authState.user.username }}</template>
          的密码；新密码长度 6~64 位
        </div>
      </div>
    </template>

    <el-form ref="formEl" :model="form" :rules="rules" label-position="top" @submit.prevent>
      <el-form-item label="原密码" prop="oldPassword">
        <el-input
          v-model="form.oldPassword"
          type="password"
          show-password
          autocomplete="current-password"
          placeholder="请输入原密码"
          @keyup.enter="onSubmit"
        />
      </el-form-item>
      <el-form-item label="新密码" prop="newPassword">
        <el-input
          v-model="form.newPassword"
          type="password"
          show-password
          autocomplete="new-password"
          placeholder="6~64 位"
          @keyup.enter="onSubmit"
        />
      </el-form-item>
      <el-form-item label="确认新密码" prop="confirm">
        <el-input
          v-model="form.confirm"
          type="password"
          show-password
          autocomplete="new-password"
          placeholder="再次输入新密码"
          @keyup.enter="onSubmit"
        />
      </el-form-item>
      <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
    </el-form>

    <template #footer>
      <div class="dlg-footer">
        <el-button :disabled="submitting" @click="onVisibleChange(false)">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="onSubmit">确定</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup>
import { reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { authState, changePassword, isUnauthorized } from '../store/auth'
import { extractErrorMessage } from '../api'

defineProps({
  modelValue: { type: Boolean, default: false }
})
const emit = defineEmits(['update:modelValue'])

const form = reactive({ oldPassword: '', newPassword: '', confirm: '' })
const formEl = ref()
const submitting = ref(false)
const error = ref('')

const rules = {
  oldPassword: [{ required: true, message: '请输入原密码', trigger: 'blur' }],
  newPassword: [
    {
      validator: (_rule, value, callback) => {
        if (!value) callback(new Error('请输入新密码'))
        else if (value.length < 6 || value.length > 64) callback(new Error('新密码长度需为 6~64 位'))
        else if (value === form.oldPassword) callback(new Error('新密码不能与原密码相同'))
        else callback()
      },
      trigger: 'blur'
    }
  ],
  confirm: [
    {
      validator: (_rule, value, callback) => {
        if (!value) callback(new Error('请再次输入新密码'))
        else if (value !== form.newPassword) callback(new Error('两次输入的新密码不一致'))
        else callback()
      },
      trigger: 'blur'
    }
  ]
}

function onOpen() {
  form.oldPassword = ''
  form.newPassword = ''
  form.confirm = ''
  error.value = ''
}

function onVisibleChange(v) {
  if (!v && submitting.value) return
  emit('update:modelValue', v)
}

async function onSubmit() {
  if (submitting.value) return
  error.value = ''
  try {
    await formEl.value.validate()
  } catch {
    return
  }
  submitting.value = true
  try {
    await changePassword(form.oldPassword, form.newPassword)
    ElMessage.success('密码已更新')
    emit('update:modelValue', false)
  } catch (e) {
    if (isUnauthorized(e)) {
      ElMessage.error('登录已过期，请重新登录')
      emit('update:modelValue', false)
    } else {
      error.value = extractErrorMessage(e)
    }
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
.dlg-footer {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
}
.dlg-footer .el-button + .el-button {
  margin-left: 0;
}
</style>
