<template>
  <ContentWrap>
    <el-form :inline="true" :model="queryParams" class="-mb-15px" label-width="88px">
      <el-form-item label="合同编号" prop="contractNo">
        <el-input v-model="queryParams.contractNo" class="!w-220px" clearable placeholder="请输入合同编号" @keyup.enter="handleQuery" />
      </el-form-item>
      <el-form-item label="合同名称" prop="contractName">
        <el-input v-model="queryParams.contractName" class="!w-240px" clearable placeholder="请输入合同名称" @keyup.enter="handleQuery" />
      </el-form-item>
      <el-form-item>
        <el-button @click="handleQuery"><Icon icon="ep:search" class="mr-5px" /> 搜索</el-button>
        <el-button @click="resetQuery"><Icon icon="ep:refresh" class="mr-5px" /> 重置</el-button>
        <el-button type="primary" @click="openForm('create')">
          <Icon icon="ep:plus" class="mr-5px" /> 新增合同
        </el-button>
      </el-form-item>
    </el-form>
  </ContentWrap>

  <ContentWrap>
    <el-table v-loading="loading" :data="list">
      <el-table-column label="合同编号" align="center" prop="contractNo" min-width="160" />
      <el-table-column label="合同名称" align="center" prop="contractName" min-width="200" />
      <el-table-column label="甲方" align="center" prop="partyA" min-width="140" />
      <el-table-column label="乙方" align="center" prop="partyB" min-width="140" />
      <el-table-column label="合同金额" align="right" min-width="140">
        <template #default="scope">{{ formatAmount(scope.row.contractAmount) }}</template>
      </el-table-column>
      <el-table-column label="签订日期" align="center" prop="signDate" min-width="110" />
      <el-table-column label="操作" align="center" width="150" fixed="right">
        <template #default="scope">
          <el-button link type="primary" @click="openForm('update', scope.row.id)">编辑</el-button>
          <el-button link type="danger" @click="handleDelete(scope.row.id)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    <Pagination v-model:limit="queryParams.pageSize" v-model:page="queryParams.pageNo" :total="total" @pagination="getList" />
  </ContentWrap>

  <Dialog v-model="dialogVisible" :title="dialogTitle" width="600">
    <el-form ref="formRef" v-loading="formLoading" :model="formData" :rules="formRules" label-width="100px">
      <el-form-item label="合同编号" prop="contractNo">
        <el-input v-model="formData.contractNo" placeholder="请输入合同编号" />
      </el-form-item>
      <el-form-item label="合同名称" prop="contractName">
        <el-input v-model="formData.contractName" placeholder="请输入合同名称" />
      </el-form-item>
      <el-form-item label="甲方" prop="partyA">
        <el-input v-model="formData.partyA" placeholder="请输入甲方" />
      </el-form-item>
      <el-form-item label="乙方" prop="partyB">
        <el-input v-model="formData.partyB" placeholder="请输入乙方" />
      </el-form-item>
      <el-form-item label="合同金额" prop="contractAmount">
        <el-input-number v-model="formData.contractAmount" :min="0" :precision="2" :step="10000" class="!w-full" controls-position="right" />
      </el-form-item>
      <el-form-item label="签订日期" prop="signDate">
        <el-date-picker v-model="formData.signDate" class="!w-full" type="date" value-format="YYYY-MM-DD" placeholder="请选择签订日期" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button :disabled="formLoading" type="primary" @click="submitForm">确 定</el-button>
      <el-button @click="dialogVisible = false">取 消</el-button>
    </template>
  </Dialog>
</template>

<script lang="ts" setup>
import request from '@/config/axios'

defineOptions({ name: 'ContractList' })

const message = useMessage()

const loading = ref(false)
const list = ref<any[]>([])
const total = ref(0)
const queryParams = reactive({ pageNo: 1, pageSize: 10, contractNo: undefined, contractName: undefined })

const dialogVisible = ref(false)
const dialogTitle = ref('')
const formLoading = ref(false)
const formType = ref('create')
const formRef = ref()
const formData = ref<any>({})

const formRules = reactive({
  contractNo: [{ required: true, message: '合同编号不能为空', trigger: 'blur' }],
  contractName: [{ required: true, message: '合同名称不能为空', trigger: 'blur' }],
  contractAmount: [{ required: true, message: '合同金额不能为空', trigger: 'blur' }]
})

const formatAmount = (a?: number) =>
  a == null ? '-' : a.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

const getList = async () => {
  loading.value = true
  try {
    const data = await request.get({ url: '/buildcloud-project/contract/page', params: queryParams })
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
  queryParams.contractNo = undefined
  queryParams.contractName = undefined
  handleQuery()
}

const openForm = async (type: string, id?: number) => {
  dialogVisible.value = true
  formType.value = type
  dialogTitle.value = type === 'create' ? '新增合同' : '编辑合同'
  formData.value = {}
  if (id) {
    formLoading.value = true
    try {
      formData.value = await request.get({ url: '/buildcloud-project/contract/get', params: { id } })
    } finally {
      formLoading.value = false
    }
  }
}

const submitForm = async () => {
  await formRef.value.validate()
  formLoading.value = true
  try {
    const url = formType.value === 'create' ? '/buildcloud-project/contract/create' : '/buildcloud-project/contract/update'
    const method = formType.value === 'create' ? request.post : request.put
    await method({ url, data: formData.value })
    message.success('操作成功')
    dialogVisible.value = false
    await getList()
  } finally {
    formLoading.value = false
  }
}

const handleDelete = async (id: number) => {
  try {
    await message.delConfirm()
    await request.delete({ url: '/buildcloud-project/contract/delete', params: { id } })
    message.success('删除成功')
    await getList()
  } catch {}
}

onMounted(() => getList())
</script>
