<template>
  <ContentWrap>
    <el-form :inline="true" :model="queryParams" class="-mb-15px" label-width="88px">
      <el-form-item label="分类名称">
        <el-input v-model="queryParams.name" class="!w-240px" clearable placeholder="请输入分类名称" @keyup.enter="handleQuery" />
      </el-form-item>
      <el-form-item>
        <el-button @click="handleQuery"><Icon icon="ep:search" class="mr-5px" /> 搜索</el-button>
        <el-button @click="resetQuery"><Icon icon="ep:refresh" class="mr-5px" /> 重置</el-button>
        <el-button type="primary" @click="openForm('create')">
          <Icon icon="ep:plus" class="mr-5px" /> 新增分类
        </el-button>
      </el-form-item>
    </el-form>
  </ContentWrap>

  <ContentWrap>
    <el-table v-loading="loading" :data="list" row-key="id">
      <el-table-column label="分类名称" align="center" prop="name" min-width="200" />
      <el-table-column label="分类编码" align="center" prop="code" min-width="160" />
      <el-table-column label="排序" align="center" prop="sort" width="90" />
      <el-table-column label="操作" align="center" width="150" fixed="right">
        <template #default="scope">
          <el-button link type="primary" @click="openForm('update', scope.row.id)">编辑</el-button>
          <el-button link type="danger" @click="handleDelete(scope.row.id)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
  </ContentWrap>

  <Dialog v-model="dialogVisible" :title="dialogTitle" width="500">
    <el-form ref="formRef" v-loading="formLoading" :model="formData" :rules="formRules" label-width="100px">
      <el-form-item label="分类名称" prop="name">
        <el-input v-model="formData.name" placeholder="请输入分类名称" />
      </el-form-item>
      <el-form-item label="分类编码" prop="code">
        <el-input v-model="formData.code" placeholder="请输入分类编码" />
      </el-form-item>
      <el-form-item label="排序" prop="sort">
        <el-input-number v-model="formData.sort" :min="0" class="!w-full" controls-position="right" />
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

defineOptions({ name: 'MaterialCategoryList' })

const message = useMessage()
const loading = ref(false)
const list = ref<any[]>([])
const queryParams = reactive({ name: undefined })

const dialogVisible = ref(false)
const dialogTitle = ref('')
const formLoading = ref(false)
const formType = ref('create')
const formRef = ref()
const formData = ref<any>({})

const formRules = reactive({
  name: [{ required: true, message: '分类名称不能为空', trigger: 'blur' }],
  code: [{ required: true, message: '分类编码不能为空', trigger: 'blur' }]
})

const getList = async () => {
  loading.value = true
  try {
    const data = await MaterialApi.getMaterialCategoryList(queryParams)
    // 分类接口通常返回 list（非分页），兼容两种结构
    list.value = Array.isArray(data) ? data : data.list || []
  } catch {
    list.value = []
  } finally {
    loading.value = false
  }
}

const handleQuery = () => getList()
const resetQuery = () => {
  queryParams.name = undefined
  handleQuery()
}

const openForm = async (type: string, id?: number) => {
  dialogVisible.value = true
  formType.value = type
  dialogTitle.value = type === 'create' ? '新增分类' : '编辑分类'
  formData.value = {}
  if (id) {
    // 分类接口暂无 get 方法，从当前列表中取（数据量小，够用）
    formData.value = { ...(list.value.find((i) => i.id === id) || {}) }
  }
}

const submitForm = async () => {
  await formRef.value.validate()
  formLoading.value = true
  try {
    const url = formType.value === 'create'
      ? '/buildcloud-material/material-category/create'
      : '/buildcloud-material/material-category/update'
    const request = (await import('@/config/axios')).default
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
    const request = (await import('@/config/axios')).default
    await request.delete({ url: '/buildcloud-material/material-category/delete', params: { id } })
    message.success('删除成功')
    await getList()
  } catch {}
}

onMounted(() => getList())
</script>
