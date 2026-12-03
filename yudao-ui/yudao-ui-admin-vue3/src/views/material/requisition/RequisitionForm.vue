<template>
  <Dialog v-model="dialogVisible" title="新增申领单" width="760">
    <el-form
      ref="formRef"
      v-loading="formLoading"
      :model="formData"
      :rules="formRules"
      label-width="100px"
    >
      <el-form-item label="申领单号" prop="reqNo">
        <el-input v-model="formData.reqNo" disabled placeholder="由系统自动生成" />
      </el-form-item>
      <el-form-item label="项目ID" prop="projectId">
        <el-input-number
          v-model="formData.projectId"
          :min="1"
          class="!w-full"
          controls-position="right"
          placeholder="请输入项目 ID"
        />
      </el-form-item>
      <el-form-item label="申领日期" prop="reqDate">
        <el-date-picker
          v-model="formData.reqDate"
          class="!w-full"
          placeholder="请选择申领日期"
          type="date"
          value-format="YYYY-MM-DD"
        />
      </el-form-item>

      <!-- 物料明细：可动态增删行 -->
      <el-form-item label="物料明细" required>
        <div class="w-full">
          <el-table :data="formData.items" border size="small">
            <el-table-column label="物料ID" min-width="140">
              <template #default="scope">
                <el-input-number
                  v-model="scope.row.materialId"
                  :min="1"
                  controls-position="right"
                  placeholder="物料 ID"
                  size="small"
                />
              </template>
            </el-table-column>
            <el-table-column label="数量" min-width="140">
              <template #default="scope">
                <el-input-number
                  v-model="scope.row.quantity"
                  :min="0.01"
                  :precision="2"
                  controls-position="right"
                  placeholder="数量"
                  size="small"
                />
              </template>
            </el-table-column>
            <el-table-column label="操作" align="center" width="90">
              <template #default="scope">
                <el-button
                  :disabled="formData.items.length <= 1"
                  link
                  size="small"
                  type="danger"
                  @click="removeItem(scope.$index)"
                >
                  删除
                </el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-button class="mt-10px" size="small" type="primary" plain @click="addItem">
            <Icon icon="ep:plus" class="mr-5px" /> 添加物料
          </el-button>
        </div>
      </el-form-item>

      <el-form-item label="备注" prop="remark">
        <el-input v-model="formData.remark" :rows="2" placeholder="请输入备注" type="textarea" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button :disabled="formLoading" type="primary" @click="submitForm"> 确 定 </el-button>
      <el-button @click="dialogVisible = false">取 消</el-button>
    </template>
  </Dialog>
</template>

<script lang="ts" setup>
import * as MaterialApi from '@/api/material'

defineOptions({ name: 'RequisitionForm' })

const message = useMessage()
const emit = defineEmits(['success'])

const dialogVisible = ref(false)
const formLoading = ref(false)
const formRef = ref()

const formData = ref<any>({
  projectId: undefined,
  reqDate: new Date().toISOString().slice(0, 10),
  remark: undefined,
  items: [{ materialId: undefined, quantity: 1 }]
})

const formRules = reactive({
  projectId: [{ required: true, message: '项目 ID 不能为空', trigger: 'blur' }],
  reqDate: [{ required: true, message: '申领日期不能为空', trigger: 'change' }]
})

/** 加一行明细 */
const addItem = () => {
  formData.value.items.push({ materialId: undefined, quantity: 1 })
}

/**
 * 删一行明细
 *
 * 至少保留一行：空明细的申领单没有业务意义，后端也会拒绝。
 * 所以最后一行的删除按钮是禁用的（见模板 disabled 绑定）。
 */
const removeItem = (index: number) => {
  if (formData.value.items.length <= 1) {
    message.warning('至少保留一行物料明细')
    return
  }
  formData.value.items.splice(index, 1)
}

const resetForm = () => {
  formData.value = {
    projectId: undefined,
    reqDate: new Date().toISOString().slice(0, 10),
    remark: undefined,
    items: [{ materialId: undefined, quantity: 1 }]
  }
  formRef.value?.resetFields()
}

const open = async (_type: string, id?: number) => {
  dialogVisible.value = true
  resetForm()
  if (id) {
    formLoading.value = true
    try {
      const data = await MaterialApi.getRequisition(id)
      formData.value = { ...data, items: data.items?.length ? data.items : formData.value.items }
    } finally {
      formLoading.value = false
    }
  }
}
defineExpose({ open })

/** 提交前校验明细完整性——后端虽会校验，但前端先拦住能少一次失败请求 */
const validateItems = (): boolean => {
  const items = formData.value.items || []
  if (items.length === 0) {
    message.warning('请至少添加一行物料明细')
    return false
  }
  for (let i = 0; i < items.length; i++) {
    const it = items[i]
    if (!it.materialId) {
      message.warning(`第 ${i + 1} 行：请填写物料 ID`)
      return false
    }
    if (!it.quantity || it.quantity <= 0) {
      message.warning(`第 ${i + 1} 行：数量必须大于 0`)
      return false
    }
  }
  return true
}

const submitForm = async () => {
  await formRef.value.validate()
  if (!validateItems()) {
    return
  }
  formLoading.value = true
  try {
    await MaterialApi.createRequisition({
      projectId: formData.value.projectId,
      reqDate: formData.value.reqDate,
      remark: formData.value.remark,
      // 只传后端需要的字段，避免把界面上的空值一起送过去
      items: formData.value.items.map((i: any) => ({
        materialId: i.materialId,
        quantity: i.quantity
      }))
    })
    message.success('创建成功（草稿），可在列表中点「提交」进入审批')
    dialogVisible.value = false
    emit('success')
  } finally {
    formLoading.value = false
  }
}
</script>
