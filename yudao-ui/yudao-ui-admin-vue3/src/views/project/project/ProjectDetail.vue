<template>
  <ContentWrap v-loading="loading">
    <template #header>
      <div class="flex items-center justify-between">
        <span class="text-16px font-bold">项目详情</span>
        <el-button @click="handleBack">
          <Icon icon="ep:back" class="mr-5px" /> 返回
        </el-button>
      </div>
    </template>

    <el-descriptions v-if="detail" :column="2" border>
      <el-descriptions-item label="项目编号">{{ detail.projectNo }}</el-descriptions-item>
      <el-descriptions-item label="项目名称">{{ detail.projectName }}</el-descriptions-item>
      <el-descriptions-item label="项目类型">
        {{ getProjectTypeLabel(detail.projectType) }}
      </el-descriptions-item>
      <el-descriptions-item label="项目状态">
        <el-tag :type="getStatusTagType(detail.status)">
          {{ getStatusLabel(detail.status) }}
        </el-tag>
      </el-descriptions-item>
      <el-descriptions-item label="合同金额">
        {{ formatAmount(detail.contractAmount) }}
      </el-descriptions-item>
      <el-descriptions-item label="负责人">{{ detail.managerName || '-' }}</el-descriptions-item>
      <el-descriptions-item label="计划开始">{{ detail.planStartDate || '-' }}</el-descriptions-item>
      <el-descriptions-item label="计划结束">{{ detail.planEndDate || '-' }}</el-descriptions-item>
      <el-descriptions-item label="创建时间">{{ detail.createTime || '-' }}</el-descriptions-item>
      <el-descriptions-item label="备注" :span="2">{{ detail.remark || '-' }}</el-descriptions-item>
    </el-descriptions>

    <el-empty v-else-if="!loading" description="未找到项目信息" />
  </ContentWrap>
</template>

<script lang="ts" setup>
import * as ProjectApi from '@/api/project/project'

defineOptions({ name: 'ProjectDetail' })

const { params } = useRoute()
const router = useRouter()

const loading = ref(false)
const detail = ref<ProjectApi.ProjectVO>()

const getStatusLabel = (status: number) => {
  const map: Record<number, string> = { 0: '草案', 1: '审批中', 2: '执行中', 3: '已完成', 4: '已终止' }
  return map[status] ?? '-'
}
const getStatusTagType = (status: number) => {
  const map: Record<number, any> = { 0: 'info', 1: 'warning', 2: 'primary', 3: 'success', 4: 'danger' }
  return map[status] ?? 'info'
}
const getProjectTypeLabel = (type: number) => {
  const map: Record<number, string> = { 1: '房建工程', 2: '市政工程', 3: '装饰装修', 4: '安装工程' }
  return map[type] ?? '-'
}
const formatAmount = (amount?: number) => {
  if (amount === null || amount === undefined) {
    return '-'
  }
  return amount.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

const getDetail = async () => {
  loading.value = true
  try {
    detail.value = await ProjectApi.getProject(Number(params.id))
  } finally {
    loading.value = false
  }
}

const handleBack = () => {
  router.back()
}

onMounted(() => {
  getDetail()
})
</script>
