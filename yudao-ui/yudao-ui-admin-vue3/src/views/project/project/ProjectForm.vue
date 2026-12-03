<template>
  <Dialog v-model="dialogVisible" :title="dialogTitle" width="680">
    <el-form
      ref="formRef"
      v-loading="formLoading"
      :model="formData"
      :rules="formRules"
      label-width="110px"
    >
      <el-row>
        <el-col :span="12">
          <el-form-item label="项目编号" prop="projectNo">
            <el-input v-model="formData.projectNo" placeholder="如 BC-2026-001" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="项目类型" prop="projectType">
            <el-select v-model="formData.projectType" class="!w-full" placeholder="请选择">
              <el-option
                v-for="item in projectTypeOptions"
                :key="item.value"
                :label="item.label"
                :value="item.value"
              />
            </el-select>
          </el-form-item>
        </el-col>
      </el-row>

      <el-form-item label="项目名称" prop="projectName">
        <el-input v-model="formData.projectName" placeholder="请输入项目名称" />
      </el-form-item>

      <el-row>
        <el-col :span="12">
          <el-form-item label="项目状态" prop="status">
            <el-select v-model="formData.status" class="!w-full" placeholder="请选择">
              <el-option
                v-for="item in statusOptions"
                :key="item.value"
                :label="item.label"
                :value="item.value"
              />
            </el-select>
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="合同金额" prop="contractAmount">
            <el-input-number
              v-model="formData.contractAmount"
              :min="0"
              :precision="2"
              :step="100000"
              class="!w-full"
              controls-position="right"
            />
          </el-form-item>
        </el-col>
      </el-row>

      <el-row>
        <el-col :span="12">
          <el-form-item label="计划开始" prop="planStartDate">
            <el-date-picker
              v-model="formData.planStartDate"
              class="!w-full"
              placeholder="计划开始日期"
              type="date"
              value-format="YYYY-MM-DD"
            />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="计划结束" prop="planEndDate">
            <el-date-picker
              v-model="formData.planEndDate"
              class="!w-full"
              placeholder="计划结束日期"
              type="date"
              value-format="YYYY-MM-DD"
            />
          </el-form-item>
        </el-col>
      </el-row>

      <el-form-item label="建设单位" prop="buildUnit">
        <el-input v-model="formData.buildUnit" placeholder="请输入建设单位" />
      </el-form-item>

      <el-form-item label="项目地址" prop="address">
        <el-input v-model="formData.address" placeholder="请输入项目地址" />
      </el-form-item>

      <el-form-item label="负责人" prop="managerUserId">
        <el-input v-model="formData.managerName" disabled placeholder="默认为当前登录用户" />
      </el-form-item>

      <el-form-item label="备注" prop="remark">
        <el-input v-model="formData.remark" :rows="3" placeholder="请输入备注" type="textarea" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button :disabled="formLoading" type="primary" @click="submitForm"> 确 定 </el-button>
      <el-button @click="dialogVisible = false">取 消</el-button>
    </template>
  </Dialog>
</template>

<script lang="ts" setup>
import * as ProjectApi from '@/api/project/project'
import { useUserStore } from '@/store/modules/user'

defineOptions({ name: 'ProjectForm' })

const { t } = useI18n()
const message = useMessage()
const userStore = useUserStore()

const dialogVisible = ref(false)
const dialogTitle = ref('')
const formLoading = ref(false)
const formType = ref('')
const formRef = ref()

/**
 * 表单默认值
 *
 * 【W8 关键修正】字段名必须与后端 ProjectSaveReqVO **逐字对齐**，否则提交失败：
 *   · 日期：planStartDate / planEndDate（不是 startDate / endDate）
 *   · 负责人：managerUserId（不是 managerId）
 *   · status 是 @NotNull 必填，新建时显式给 0（草案）
 * 之前按前端直觉命名，接口报「项目状态不能为空」——这类错误单测测不出来，
 * 只有端到端调用才会暴露。
 */
const createDefault = (): any => ({
  id: undefined,
  projectNo: undefined,
  projectName: undefined,
  projectType: 1,
  status: 0,
  contractAmount: 0,
  planStartDate: undefined,
  planEndDate: undefined,
  buildUnit: undefined,
  address: undefined,
  managerUserId: userStore.getUser.id,
  managerName: userStore.getUser.nickname,
  remark: undefined
})

const formData = ref<any>(createDefault())

const formRules = reactive({
  projectNo: [{ required: true, message: '项目编号不能为空', trigger: 'blur' }],
  projectName: [{ required: true, message: '项目名称不能为空', trigger: 'blur' }],
  projectType: [{ required: true, message: '项目类型不能为空', trigger: 'change' }],
  status: [{ required: true, message: '项目状态不能为空', trigger: 'change' }]
})

const projectTypeOptions = [
  { label: '房建工程', value: 1 },
  { label: '市政工程', value: 2 },
  { label: '装饰装修', value: 3 },
  { label: '安装工程', value: 4 }
]

const statusOptions = [
  { label: '草案', value: 0 },
  { label: '审批中', value: 1 },
  { label: '执行中', value: 2 },
  { label: '已完成', value: 3 },
  { label: '已终止', value: 4 }
]

const resetForm = () => {
  formData.value = createDefault()
  formRef.value?.resetFields()
}

const open = async (type: string, id?: number) => {
  dialogVisible.value = true
  dialogTitle.value = type === 'create' ? '新增项目' : '编辑项目'
  formType.value = type
  resetForm()
  if (id) {
    formLoading.value = true
    try {
      const data = await ProjectApi.getProject(id)
      // 后端返回的是 ProjectRespVO，字段名与 SaveReqVO 大部分一致，
      // 但可能带额外的展示字段（如 deptName），提交时后端会忽略多余字段
      formData.value = { ...formData.value, ...data }
      formData.value.managerName = data.managerName || userStore.getUser.nickname
    } finally {
      formLoading.value = false
    }
  }
}
defineExpose({ open })

/** 提交前把不需要的展示字段剔掉，避免后端严格校验时被拒 */
const buildPayload = () => {
  const d = formData.value
  return {
    id: d.id,
    projectNo: d.projectNo,
    projectName: d.projectName,
    projectType: d.projectType,
    status: d.status,
    contractAmount: d.contractAmount,
    planStartDate: d.planStartDate,
    planEndDate: d.planEndDate,
    buildUnit: d.buildUnit,
    address: d.address,
    managerUserId: d.managerUserId || userStore.getUser.id,
    // deptId 在新建时可能为空：用 0 占位而不是 undefined，
    // 因为 ProjectVO 的 deptId 是必填 number。后端对 0 会按「未指定部门」处理。
    deptId: d.deptId ?? 0,
    remark: d.remark
  }
}

const emit = defineEmits(['success'])
const submitForm = async () => {
  await formRef.value.validate()
  formLoading.value = true
  try {
    const payload = buildPayload()
    if (formType.value === 'create') {
      await ProjectApi.createProject(payload)
      message.success(t('common.createSuccess'))
    } else {
      await ProjectApi.updateProject(payload)
      message.success(t('common.updateSuccess'))
    }
    dialogVisible.value = false
    emit('success')
  } catch (e) {
    // 后端校验失败时把原因透出来，比只弹「操作失败」有用得多
    console.error('[ProjectForm] 提交失败', e)
  } finally {
    formLoading.value = false
  }
}
</script>
