<template>
  <ContentWrap>
    <el-form :inline="true" :model="queryParams" class="-mb-15px" label-width="88px">
      <el-form-item label="合同ID">
        <el-input v-model="queryParams.contractId" class="!w-200px" clearable placeholder="合同 ID" @keyup.enter="handleQuery" />
      </el-form-item>
      <el-form-item>
        <el-button @click="handleQuery"><Icon icon="ep:search" class="mr-5px" /> 搜索</el-button>
        <el-button @click="resetQuery"><Icon icon="ep:refresh" class="mr-5px" /> 重置</el-button>
      </el-form-item>
    </el-form>
  </ContentWrap>

  <ContentWrap>
    <el-table v-loading="loading" :data="list">
      <el-table-column label="合同ID" align="center" prop="contractId" width="100" />
      <el-table-column label="期次" align="center" prop="periodNo" width="90" />
      <el-table-column label="计划付款日期" align="center" prop="planDate" min-width="130" />
      <el-table-column label="计划金额" align="right" min-width="140">
        <template #default="scope">{{ formatMoney(scope.row.planAmount) }}</template>
      </el-table-column>
      <el-table-column label="已付金额" align="right" min-width="140">
        <template #default="scope">{{ formatMoney(scope.row.paidAmount) }}</template>
      </el-table-column>
      <el-table-column label="状态" align="center" min-width="110">
        <template #default="scope">
          <el-tag :type="getPayStatusTag(scope.row.status)" size="small">
            {{ getPayStatusLabel(scope.row.status) }}
          </el-tag>
        </template>
      </el-table-column>
    </el-table>
    <Pagination v-model:limit="queryParams.pageSize" v-model:page="queryParams.pageNo" :total="total" @pagination="getList" />
  </ContentWrap>
</template>

<script lang="ts" setup>
import request from '@/config/axios'

defineOptions({ name: 'PaymentPlanList' })

const loading = ref(false)
const list = ref<any[]>([])
const total = ref(0)
const queryParams = reactive({ pageNo: 1, pageSize: 10, contractId: undefined })

const formatMoney = (v?: number) =>
  v == null ? '-' : v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

/**
 * 付款状态（与后端 PaymentPlanStatusEnum 对齐）
 * 0 未付 / 1 部分付款 / 2 已付清 / 3 逾期
 */
const getPayStatusLabel = (s: number) => {
  const map: Record<number, string> = { 0: '未付款', 1: '部分付款', 2: '已付清', 3: '已逾期' }
  return map[s] ?? '-'
}
const getPayStatusTag = (s: number) => {
  const map: Record<number, any> = { 0: 'info', 1: 'warning', 2: 'success', 3: 'danger' }
  return map[s] ?? 'info'
}

const getList = async () => {
  loading.value = true
  try {
    const data = await request.get({
      url: '/buildcloud-project/contract-payment-plan/page',
      params: queryParams
    })
    list.value = data.list || []
    total.value = data.total || 0
  } catch {
    list.value = []
    total.value = 0
  } finally {
    loading.value = false
  }
}

const handleQuery = () => {
  queryParams.pageNo = 1
  getList()
}
const resetQuery = () => {
  queryParams.contractId = undefined
  handleQuery()
}

onMounted(() => getList())
</script>
