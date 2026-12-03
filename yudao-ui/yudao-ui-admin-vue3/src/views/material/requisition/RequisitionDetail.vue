<template>
  <ContentWrap v-loading="loading">
    <template #header>
      <div class="flex items-center justify-between">
        <span class="text-16px font-bold">申领单详情</span>
        <el-button @click="handleBack">
          <Icon icon="ep:back" class="mr-5px" /> 返回
        </el-button>
      </div>
    </template>

    <el-descriptions v-if="detail" :column="2" border>
      <el-descriptions-item label="申领单号">{{ detail.reqNo }}</el-descriptions-item>
      <el-descriptions-item label="项目">{{ detail.projectName || detail.projectId }}</el-descriptions-item>
      <el-descriptions-item label="申请人">{{ detail.applicantName || '-' }}</el-descriptions-item>
      <el-descriptions-item label="申领日期">{{ detail.reqDate || '-' }}</el-descriptions-item>
      <el-descriptions-item label="状态">
        <el-tag :type="getStatusTagType(detail.status)">
          {{ getStatusLabel(detail.status) }}
        </el-tag>
      </el-descriptions-item>
      <el-descriptions-item label="创建时间">{{ detail.createTime || '-' }}</el-descriptions-item>
      <el-descriptions-item label="备注" :span="2">{{ detail.remark || '-' }}</el-descriptions-item>
    </el-descriptions>

    <!-- 物料明细 -->
    <div v-if="detail && detail.items && detail.items.length" class="mt-20px">
      <div class="mb-10px text-14px font-bold">物料明细</div>
      <el-table :data="detail.items" border size="small">
        <el-table-column label="序号" type="index" align="center" width="70" />
        <el-table-column label="物料" align="center" min-width="180">
          <template #default="scope">
            {{ scope.row.materialName || `物料 ID ${scope.row.materialId}` }}
          </template>
        </el-table-column>
        <el-table-column label="数量" align="right" prop="quantity" min-width="120" />
        <el-table-column label="单位" align="center" prop="unit" min-width="90" />
      </el-table>
    </div>

    <el-empty v-else-if="!loading && detail" description="该申领单没有物料明细" />
    <el-empty v-else-if="!loading" description="未找到申领单信息" />
  </ContentWrap>
</template>

<script lang="ts" setup>
import * as MaterialApi from '@/api/material'

defineOptions({ name: 'RequisitionDetail' })

const { params } = useRoute()
const router = useRouter()

const loading = ref(false)
const detail = ref<MaterialApi.RequisitionVO>()

const getStatusLabel = (status: number) => {
  const map: Record<number, string> = {
    0: '草稿',
    1: '审批中',
    2: '已扣减',
    3: '已驳回',
    4: '已取消'
  }
  return map[status] ?? '-'
}
const getStatusTagType = (status: number) => {
  const map: Record<number, any> = { 0: 'info', 1: 'warning', 2: 'success', 3: 'danger', 4: 'info' }
  return map[status] ?? 'info'
}

const getDetail = async () => {
  loading.value = true
  try {
    detail.value = await MaterialApi.getRequisition(Number(params.id))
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
