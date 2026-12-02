<template>
  <!-- 搜索区：按基座约定用 el-form inline -->
  <ContentWrap>
    <el-form
      ref="queryFormRef"
      :inline="true"
      :model="queryParams"
      class="-mb-15px"
      label-width="88px"
    >
      <el-form-item label="项目编号" prop="projectNo">
        <el-input
          v-model="queryParams.projectNo"
          class="!w-240px"
          clearable
          placeholder="请输入项目编号"
          @keyup.enter="handleQuery"
        />
      </el-form-item>
      <el-form-item label="项目名称" prop="projectName">
        <el-input
          v-model="queryParams.projectName"
          class="!w-240px"
          clearable
          placeholder="请输入项目名称"
          @keyup.enter="handleQuery"
        />
      </el-form-item>
      <el-form-item label="项目状态" prop="status">
        <el-select
          v-model="queryParams.status"
          class="!w-240px"
          clearable
          placeholder="请选择状态"
        >
          <el-option
            v-for="item in statusOptions"
            :key="item.value"
            :label="item.label"
            :value="item.value"
          />
        </el-select>
      </el-form-item>
      <el-form-item>
        <el-button @click="handleQuery">
          <Icon icon="ep:search" class="mr-5px" /> 搜索
        </el-button>
        <el-button @click="resetQuery">
          <Icon icon="ep:refresh" class="mr-5px" /> 重置
        </el-button>
        <el-button v-hasPermi="['project:project:create']" type="primary" @click="openForm('create')">
          <Icon icon="ep:plus" class="mr-5px" /> 新增
        </el-button>
      </el-form-item>
    </el-form>
  </ContentWrap>

  <!-- 列表 -->
  <ContentWrap>
    <el-table v-loading="loading" :data="list">
      <el-table-column label="项目编号" align="center" prop="projectNo" min-width="140" />
      <el-table-column label="项目名称" align="center" prop="projectName" min-width="200" />
      <el-table-column label="项目类型" align="center" prop="projectType" min-width="100">
        <template #default="scope">
          <dict-tag :type="DICT_TYPE.PROJECT_TYPE" :value="scope.row.projectType" />
        </template>
      </el-table-column>
      <el-table-column label="状态" align="center" prop="status" min-width="100">
        <template #default="scope">
          <el-tag :type="getStatusTagType(scope.row.status)">
            {{ getStatusLabel(scope.row.status) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="合同金额" align="right" prop="contractAmount" min-width="120">
        <template #default="scope">
          {{ formatAmount(scope.row.contractAmount) }}
        </template>
      </el-table-column>
      <el-table-column label="计划开始" align="center" prop="planStartDate" min-width="110" />
      <el-table-column label="计划结束" align="center" prop="planEndDate" min-width="110" />
      <el-table-column label="负责人" align="center" prop="managerName" min-width="100">
        <template #default="scope">{{ scope.row.managerName || "-" }}</template>
      </el-table-column>
      <el-table-column label="创建时间" align="center" prop="createTime" min-width="160" />
      <el-table-column label="操作" align="center" min-width="180" fixed="right">
        <template #default="scope">
          <el-button link type="primary" @click="openDetail(scope.row.id)"> 详情 </el-button>
          <el-button
            v-hasPermi="['project:project:update']"
            link
            type="primary"
            @click="openForm('update', scope.row.id)"
          >
            编辑
          </el-button>
          <el-button
            v-hasPermi="['project:project:delete']"
            link
            type="danger"
            @click="handleDelete(scope.row.id)"
          >
            删除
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

  <!-- 新增 / 编辑表单 -->
  <ProjectForm ref="formRef" @success="getList" />
</template>

<script lang="ts" setup>
import { DICT_TYPE, getIntDictOptions } from '@/utils/dict'
import * as ProjectApi from '@/api/project/project'
import ProjectForm from './ProjectForm.vue'

defineOptions({ name: 'ProjectList' })

const { currentRoute, push } = useRouter()
const message = useMessage()

const loading = ref(false)
const list = ref<ProjectApi.ProjectVO[]>([])
const total = ref(0)
const queryFormRef = ref()

const queryParams = reactive({
  pageNo: 1,
  pageSize: 10,
  projectNo: undefined,
  projectName: undefined,
  status: undefined
})

/**
 * 项目状态选项
 *
 * 与后端 `ProjectStatusEnum` 对齐。之所以在前端也维护一份，
 * 是因为列表筛选需要在请求发出前就展示选项（不能等接口返回）。
 * 后端若新增状态，这里要同步——
 */
const statusOptions = [
  { label: '草案', value: 0 },
  { label: '审批中', value: 1 },
  { label: '执行中', value: 2 },
  { label: '已完成', value: 3 },
  { label: '已终止', value: 4 }
]

const getStatusLabel = (status: number) =>
  statusOptions.find((s) => s.value === status)?.label ?? '-'

/**
 * 状态对应的标签颜色
 *
 * 语义映射：草案=灰（未开始）、审批中=橙（等待）、执行中=蓝（进行）、
 * 已完成=绿（成功）、已终止=红（失败）
 */
const getStatusTagType = (status: number) => {
  const map: Record<number, any> = { 0: 'info', 1: 'warning', 2: 'primary', 3: 'success', 4: 'danger' }
  return map[status] ?? 'info'
}

/** 金额格式化：千分位 + 两位小数 */
const formatAmount = (amount?: number) => {
  if (amount === null || amount === undefined) {
    return '-'
  }
  return amount.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

/** 查询列表 */
const getList = async () => {
  loading.value = true
  try {
    const data = await ProjectApi.getProjectPage(queryParams)
    list.value = data.list
    total.value = data.total
  } finally {
    loading.value = false
  }
}

/** 搜索 */
const handleQuery = () => {
  queryParams.pageNo = 1
  getList()
}

/** 重置 */
const resetQuery = () => {
  queryFormRef.value?.resetFields()
  handleQuery()
}

/** 打开表单 */
const formRef = ref()
const openForm = (type: string, id?: number) => {
  formRef.value.open(type, id)
}

/** 打开详情 */
const openDetail = (id: number) => {
  push({ name: 'ProjectDetail', params: { id } })
}

/** 删除 */
const handleDelete = async (id: number) => {
  try {
    await message.delConfirm()
    await ProjectApi.deleteProject(id)
    message.success('删除成功')
    await getList()
  } catch {}
}

/** 初始化 */
onMounted(() => {
  getList()
})
</script>
