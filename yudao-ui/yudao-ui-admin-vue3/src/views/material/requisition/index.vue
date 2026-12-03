<template>
  <ContentWrap>
    <el-form
      ref="queryFormRef"
      :inline="true"
      :model="queryParams"
      class="-mb-15px"
      label-width="88px"
    >
      <el-form-item label="申领单号" prop="reqNo">
        <el-input
          v-model="queryParams.reqNo"
          class="!w-220px"
          clearable
          placeholder="请输入单号"
          @keyup.enter="handleQuery"
        />
      </el-form-item>
      <el-form-item label="项目" prop="projectId">
        <el-input v-model="queryParams.projectId" class="!w-180px" clearable placeholder="项目 ID" />
      </el-form-item>
      <el-form-item label="状态" prop="status">
        <el-select v-model="queryParams.status" class="!w-180px" clearable placeholder="请选择状态">
          <el-option
            v-for="item in statusOptions"
            :key="item.value"
            :label="item.label"
            :value="item.value"
          />
        </el-select>
      </el-form-item>
      <el-form-item>
        <el-button @click="handleQuery"><Icon icon="ep:search" class="mr-5px" /> 搜索</el-button>
        <el-button @click="resetQuery"><Icon icon="ep:refresh" class="mr-5px" /> 重置</el-button>
        <el-button type="primary" @click="openForm('create')">
          <Icon icon="ep:plus" class="mr-5px" /> 新增申领
        </el-button>
      </el-form-item>
    </el-form>
  </ContentWrap>

  <ContentWrap>
    <el-table v-loading="loading" :data="list">
      <el-table-column label="申领单号" align="center" prop="reqNo" min-width="170" />
      <el-table-column label="项目" align="center" prop="projectName" min-width="160" />
      <el-table-column label="申请人" align="center" prop="applicantName" min-width="100" />
      <el-table-column label="申领日期" align="center" prop="reqDate" min-width="110" />
      <el-table-column label="状态" align="center" prop="status" min-width="110">
        <template #default="scope">
          <el-tag :type="getStatusTagType(scope.row.status)">
            {{ getStatusLabel(scope.row.status) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="物料明细" align="center" min-width="200">
        <template #default="scope">
          <span v-if="!scope.row.items || scope.row.items.length === 0" class="text-gray-400">
            无明细
          </span>
          <el-tooltip v-else :content="formatItems(scope.row.items)" placement="top">
            <span>{{ scope.row.items.length }} 种物料</span>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" align="center" prop="createTime" min-width="160" />
      <el-table-column label="操作" align="center" min-width="220" fixed="right">
        <template #default="scope">
          <el-button
            v-if="scope.row.status === 0"
            :loading="submittingId === scope.row.id"
            link
            type="primary"
            @click="handleSubmit(scope.row)"
          >
            提交
          </el-button>
          <el-button link type="primary" @click="openDetail(scope.row.id)"> 详情 </el-button>
          <el-button
            v-if="scope.row.status === 0"
            link
            type="danger"
            @click="handleCancel(scope.row.id)"
          >
            作废
          </el-button>
        </template>
      </el-table-column>
    </el-table>
    <Pagination
      v-model:limit="queryParams.pageSize"
      v-model:page="queryParams.pageNo"
      :total="total"
      @pagination="getList"
    />
  </ContentWrap>

  <RequisitionForm ref="formRef" @success="getList" />
</template>

<script lang="ts" setup>
import * as MaterialApi from '@/api/material'
import RequisitionForm from './RequisitionForm.vue'

defineOptions({ name: 'RequisitionList' })

const { push } = useRouter()
const message = useMessage()

const loading = ref(false)
const list = ref<MaterialApi.RequisitionVO[]>([])
const total = ref(0)
const queryFormRef = ref()
const submittingId = ref<number>()

const queryParams = reactive({
  pageNo: 1,
  pageSize: 10,
  reqNo: undefined,
  projectId: undefined,
  status: undefined
})

/**
 * 申领状态选项
 *
 * 与后端 `RequisitionStatusEnum` 对齐。
 * 关键：只有 status=0（草稿）可以提交和作废——提交后单据进入审批，
 * 作废会保留库存流水与审批记录，保证可追溯。
 */
const statusOptions = [
  { label: '草稿', value: 0 },
  { label: '审批中', value: 1 },
  { label: '已扣减', value: 2 },
  { label: '已驳回', value: 3 },
  { label: '已取消', value: 4 }
]

const getStatusLabel = (status: number) =>
  statusOptions.find((s) => s.value === status)?.label ?? '-'

const getStatusTagType = (status: number) => {
  const map: Record<number, any> = {
    0: 'info',
    1: 'warning',
    2: 'success',
    3: 'danger',
    4: 'info'
  }
  return map[status] ?? 'info'
}

/** 明细摘要：物料名 × 数量 */
const formatItems = (items: MaterialApi.RequisitionItemVO[]) => {
  return items.map((i) => `${i.materialName || '物料' + i.materialId} × ${i.quantity}`).join('，')
}

const getList = async () => {
  loading.value = true
  try {
    const data = await MaterialApi.getRequisitionPage(queryParams)
    list.value = data.list
    total.value = data.total
  } finally {
    loading.value = false
  }
}

const handleQuery = () => {
  queryParams.pageNo = 1
  getList()
}

const resetQuery = () => {
  queryFormRef.value?.resetFields()
  handleQuery()
}

const formRef = ref()
const openForm = (type: string, id?: number) => {
  formRef.value.open(type, id)
}

const openDetail = (id: number) => {
  push({ name: 'RequisitionDetail', params: { id } })
}

/**
 * 提交申领单
 *
 * 二次确认是必要的：提交会触发库存预扣（V2）或行锁扣减（V1），
 * 一旦成功就产生库存变动，误点代价高。
 */
const handleSubmit = async (row: MaterialApi.RequisitionVO) => {
  try {
    await message.confirm(`确认提交申领单【${row.reqNo}】？提交后将进入审批流程。`)
    submittingId.value = row.id
    await MaterialApi.submitRequisition(row.id)
    message.success('提交成功')
    await getList()
  } catch {
    // 用户取消或接口报错，均无需额外提示（message 组件已提示）
  } finally {
    submittingId.value = undefined
  }
}

// 申领单不做物理删除，只作废（后端无 delete 接口，作废可保留审批与库存流水痕迹）
const handleCancel = async (id: number) => {
  try {
    await message.confirm('作废后该申领单不可再提交，确认作废？')
    await MaterialApi.cancelRequisition(id)
    message.success('已作废')
    await getList()
  } catch {}
}

onMounted(() => {
  getList()
})
</script>
