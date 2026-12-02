<template>
  <ContentWrap>
    <el-form :inline="true" :model="queryParams" class="-mb-15px" label-width="88px">
      <el-form-item label="物料名称" prop="name">
        <el-input v-model="queryParams.name" class="!w-240px" clearable placeholder="请输入物料名称" @keyup.enter="handleQuery" />
      </el-form-item>
      <el-form-item label="物料编号" prop="materialNo">
        <el-input v-model="queryParams.materialNo" class="!w-200px" clearable placeholder="请输入物料编码" @keyup.enter="handleQuery" />
      </el-form-item>
      <el-form-item>
        <el-button @click="handleQuery"><Icon icon="ep:search" class="mr-5px" /> 搜索</el-button>
        <el-button @click="resetQuery"><Icon icon="ep:refresh" class="mr-5px" /> 重置</el-button>
        <el-button type="primary" @click="openForm('create')">
          <Icon icon="ep:plus" class="mr-5px" /> 新增物料
        </el-button>
      </el-form-item>
    </el-form>
  </ContentWrap>

  <ContentWrap>
    <el-table v-loading="loading" :data="list">
      <el-table-column label="物料编号" align="center" prop="materialNo" min-width="140" />
      <el-table-column label="物料名称" align="center" prop="name" min-width="180" />
      <el-table-column label="规格" align="center" prop="spec" min-width="140" />
      <el-table-column label="单位" align="center" prop="unit" min-width="80" />
      <el-table-column label="单价" align="right" min-width="120">
        <template #default="scope">{{ formatMoney(scope.row.price) }}</template>
      </el-table-column>
      <el-table-column label="操作" align="center" width="150" fixed="right">
        <template #default="scope">
          <el-button link type="primary" @click="openForm('update', scope.row.id)">编辑</el-button>
          <el-button link type="danger" @click="handleDelete(scope.row.id)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    <Pagination v-model:limit="queryParams.pageSize" v-model:page="queryParams.pageNo" :total="total" @pagination="getList" />
  </ContentWrap>

  <Dialog v-model="dialogVisible" :title="dialogTitle" width="560">
    <el-form ref="formRef" v-loading="formLoading" :model="formData" :rules="formRules" label-width="100px">
      <el-form-item label="物料编号" prop="materialNo">
        <el-input v-model="formData.materialNo" placeholder="请输入物料编号" />
      </el-form-item>
      <el-form-item label="物料名称" prop="name">
        <el-input v-model="formData.name" placeholder="请输入物料名称" />
      </el-form-item>
      <el-form-item label="规格" prop="spec">
        <el-input v-model="formData.spec" placeholder="如 C30、HRB400" />
      </el-form-item>
      <el-form-item label="单位" prop="unit">
        <el-input v-model="formData.unit" placeholder="如 吨、立方米、米" />
      </el-form-item>
      <el-form-item label="单价" prop="price">
        <el-input-number v-model="formData.price" :min="0" :precision="2" class="!w-full" controls-position="right" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button :disabled="formLoading" type="primary" @click="submitForm">确 定</el-button>
      <el-button @click="dialogVisible = false">取 消</el-button>
    </template>
  </Dialog>
</template>

<script lang="ts" setup>
import * as MaterialApi from '@/api/material'

defineOptions({ name: 'MaterialList' })

const message = useMessage()
const loading = ref(false)
const list = ref<any[]>([])
const total = ref(0)
const queryParams = reactive({ pageNo: 1, pageSize: 10, name: undefined, materialNo: undefined })

const dialogVisible = ref(false)
const dialogTitle = ref('')
const formLoading = ref(false)
const formType = ref('create')
const formRef = ref()
const formData = ref<any>({})

const formRules = reactive({
  materialNo: [{ required: true, message: '物料编号不能为空', trigger: 'blur' }],
  name: [{ required: true, message: '物料名称不能为空', trigger: 'blur' }],
  unit: [{ required: true, message: '单位不能为空', trigger: 'blur' }]
})

const formatMoney = (v?: number) =>
  v == null ? '-' : v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

const getList = async () => {
  loading.value = true
  try {
    const data = await MaterialApi.getMaterialPage(queryParams)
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
  queryParams.name = undefined
  queryParams.materialNo = undefined
  handleQuery()
}

const openForm = async (type: string, id?: number) => {
  dialogVisible.value = true
  formType.value = type
  dialogTitle.value = type === 'create' ? '新增物料' : '编辑物料'
  formData.value = {}
  if (id) {
    formLoading.value = true
    try {
      formData.value = await MaterialApi.getMaterial(id)
    } finally {
      formLoading.value = false
    }
  }
}

const submitForm = async () => {
  await formRef.value.validate()
  formLoading.value = true
  try {
    if (formType.value === 'create') {
      await MaterialApi.createMaterial(formData.value)
    } else {
      await MaterialApi.updateMaterial(formData.value)
    }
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
    await MaterialApi.deleteMaterial(id)
    message.success('删除成功')
    await getList()
  } catch {}
}

onMounted(() => getList())
</script>
