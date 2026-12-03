<template>
  <ContentWrap>
    <el-form :inline="true" :model="queryParams" class="-mb-15px" label-width="88px">
      <el-form-item label="项目ID" prop="projectId">
        <el-input v-model="queryParams.projectId" class="!w-200px" clearable placeholder="项目 ID" />
      </el-form-item>
      <el-form-item label="物料ID" prop="materialId">
        <el-input v-model="queryParams.materialId" class="!w-200px" clearable placeholder="物料 ID" />
      </el-form-item>
      <el-form-item>
        <el-button @click="handleQuery"><Icon icon="ep:search" class="mr-5px" /> 搜索</el-button>
        <el-button @click="resetQuery"><Icon icon="ep:refresh" class="mr-5px" /> 重置</el-button>
        <el-button :loading="reconciling" type="warning" @click="handleReconcile">
          <Icon icon="ep:refresh-right" class="mr-5px" /> 立即对账
        </el-button>
      </el-form-item>
    </el-form>
  </ContentWrap>

  <ContentWrap>
    <el-table v-loading="loading" :data="list">
      <el-table-column label="项目" align="center" prop="projectName" min-width="160" />
      <el-table-column label="物料" align="center" prop="materialName" min-width="160" />
      <el-table-column label="可用数量" align="right" prop="availableQty" min-width="130">
        <template #default="scope">
          <span class="font-bold text-blue-600">{{ formatQty(scope.row.availableQty) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="锁定数量" align="right" prop="lockedQty" min-width="130">
        <template #default="scope">
          <span class="text-orange-500">{{ formatQty(scope.row.lockedQty) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="单位" align="center" prop="unit" min-width="80" />
    </el-table>
    <Pagination
      v-model:limit="queryParams.pageSize"
      v-model:page="queryParams.pageNo"
      :total="total"
      @pagination="getList"
    />
  </ContentWrap>

  <ContentWrap title="库存流水（最近变更）">
    <el-empty v-if="logHint" :description="logHint" :image-size="72" />
    <el-table v-else v-loading="logLoading" :data="logList" size="small">
      <el-table-column label="业务类型" align="center" min-width="110">
        <template #default="scope">
          <el-tag :type="getBizTypeTag(scope.row.bizType)" size="small">
            {{ getBizTypeLabel(scope.row.bizType) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="业务单号" align="center" prop="bizNo" min-width="180" />
      <el-table-column label="数量" align="right" prop="quantity" min-width="110">
        <template #default="scope">
          <span :class="scope.row.quantity >= 0 ? 'text-green-600' : 'text-red-500'">
            {{ scope.row.quantity >= 0 ? '+' : '' }}{{ formatQty(scope.row.quantity) }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="变动后余额" align="right" prop="balanceAfter" min-width="130">
        <template #default="scope">{{ formatQty(scope.row.balanceAfter) }}</template>
      </el-table-column>
      <el-table-column label="创建时间" align="center" prop="createTime" min-width="160" />
    </el-table>
  </ContentWrap>
</template>

<script lang="ts" setup>
import * as MaterialApi from '@/api/material'

defineOptions({ name: 'MaterialStock' })

const message = useMessage()

const loading = ref(false)
const logLoading = ref(false)
const reconciling = ref(false)
const list = ref<MaterialApi.StockVO[]>([])
const logList = ref<any[]>([])
const logHint = ref('')
const total = ref(0)

const queryParams = reactive({
  pageNo: 1,
  pageSize: 10,
  projectId: undefined,
  materialId: undefined
})

const formatQty = (qty?: number) => {
  if (qty === null || qty === undefined) {
    return '-'
  }
  return qty.toLocaleString('zh-CN', { minimumFractionDigits: 0, maximumFractionDigits: 4 })
}

/**
 * 业务类型映射（与后端 StockBizTypeEnum 对齐）
 *
 * 数量用带符号表示：入库为正、申领为负、冲正用于修复差异。
 */
const BIZ_TYPES: Record<number, { label: string; tag: any }> = {
  1: { label: '入库', tag: 'success' },
  2: { label: '申领出库', tag: 'warning' },
  3: { label: '退料入库', tag: 'primary' },
  4: { label: '冲正', tag: 'danger' }
}
const getBizTypeLabel = (t: number) => BIZ_TYPES[t]?.label ?? `类型${t}`
const getBizTypeTag = (t: number) => BIZ_TYPES[t]?.tag ?? 'info'

const getList = async () => {
  loading.value = true
  try {
    const data = await MaterialApi.getStockPage(queryParams)
    list.value = data.list
    total.value = data.total
  } finally {
    loading.value = false
  }
}

/**
 * 流水查询
 *
 * 单独拉一份「最近的流水」，不跟库存列表分页耦合——
 * 库存列表看「当前有多少」，流水看「怎么变来的」，是两个不同的关注点。
 */
const getLogs = async () => {
  // 流水表 bc_stock_log 按 project_id 分 32 片，后端要求必须带分片键，
  // 否则会广播全部分片（见错误码 1102120000 STOCK_LOG_SHARDING_KEY_REQUIRED）。
  // 未填项目 ID 时直接跳过，避免发出必然失败的请求。
  if (!queryParams.projectId) {
    logList.value = []
    logHint.value = '填写项目 ID 后可查看库存流水'
    return
  }
  logLoading.value = true
  logHint.value = ''
  try {
    const data = await MaterialApi.getStockLogPage({
      pageNo: 1,
      pageSize: 10,
      projectId: queryParams.projectId
    })
    logList.value = data.list || []
  } catch {
    logList.value = []
  } finally {
    logLoading.value = false
  }
}

const handleQuery = () => {
  queryParams.pageNo = 1
  getList()
  getLogs()
}

const resetQuery = () => {
  queryParams.projectId = undefined
  queryParams.materialId = undefined
  handleQuery()
}

/**
 * 手动触发对账
 *
 * 对账是「事后兜底」手段：检查 Redis 预扣与 DB 流水是否一致，
 * 发现差异（D1/D2/D3）后修复。演示时手动触发能看到完整效果。
 */
const handleReconcile = async () => {
  try {
    await message.confirm('将检查 Redis 预扣与数据库流水的一致性，发现差异会自动修复。是否继续？')
    reconciling.value = true
    await MaterialApi.triggerReconcile()
    message.success('对账完成，请查看后端日志确认修复明细')
    await handleQuery()
  } catch {
  } finally {
    reconciling.value = false
  }
}

onMounted(() => {
  getList()
  getLogs()
})
</script>
