<template>
  <div v-loading="loading">
    <!-- 概览卡片：四个关键指标 -->
    <el-row :gutter="16" class="mb-16px">
      <el-col v-for="card in overviewCards" :key="card.label" :span="6">
        <el-card shadow="hover">
          <div class="flex flex-col">
            <span class="text-13px text-gray-500">{{ card.label }}</span>
            <span class="mt-8px text-24px font-bold" :class="card.color">{{ card.value }}</span>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 报表导出任务 -->
    <ContentWrap title="报表导出任务">
      <template #header>
        <el-button type="primary" size="small" @click="openCreateJob">
          <Icon icon="ep:plus" class="mr-5px" /> 新建导出任务
        </el-button>
      </template>
      <el-table v-loading="jobLoading" :data="jobList" size="small">
        <el-table-column label="任务编号" align="center" prop="id" width="100" />
        <el-table-column label="报表类型" align="center" prop="reportType" min-width="140">
          <template #default="scope">
            {{ getReportTypeLabel(scope.row.reportType) }}
          </template>
        </el-table-column>
        <el-table-column label="状态" align="center" prop="status" min-width="110">
          <template #default="scope">
            <el-tag :type="getJobStatusTag(scope.row.status)" size="small">
              {{ getJobStatusLabel(scope.row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="进度" align="center" min-width="140">
          <template #default="scope">
            <el-progress
              v-if="scope.row.status === 1"
              :percentage="scope.row.progress || 0"
              size="small"
            />
            <span v-else class="text-gray-400">-</span>
          </template>
        </el-table-column>
        <el-table-column label="错误信息" align="center" prop="errorMsg" min-width="180">
          <template #default="scope">
            <span class="text-red-500 text-12px">{{ scope.row.errorMsg || '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" align="center" prop="createTime" min-width="160" />
        <el-table-column label="操作" align="center" width="120" fixed="right">
          <template #default="scope">
            <el-button
              v-if="scope.row.status === 2 && scope.row.fileUrl"
              link
              type="primary"
              @click="handleDownload(scope.row.fileUrl)"
            >
              下载
            </el-button>
            <span v-else class="text-gray-400 text-12px">-</span>
          </template>
        </el-table-column>
      </el-table>
      <Pagination
        v-model:limit="jobParams.pageSize"
        v-model:page="jobParams.pageNo"
        :total="jobTotal"
        @pagination="getJobs"
      />
    </ContentWrap>
  </div>
</template>

<script lang="ts" setup>
import request from '@/config/axios'

defineOptions({ name: 'ReportDashboard' })

const message = useMessage()

const loading = ref(false)
const jobLoading = ref(false)
const jobList = ref<any[]>([])
const jobTotal = ref(0)

const jobParams = reactive({ pageNo: 1, pageSize: 10 })

/**
 * 概览卡片
 *
 * 当前用占位数据——报表汇总接口（ReportSummaryController）返回的结构
 * 需要与后端对齐后再接入。这里先给出布局骨架，
 * 避免「页面空白」比「数据不准」更让人困惑。
 */
const overviewCards = ref([
  { label: '在建项目', value: '-', color: 'text-blue-600' },
  { label: '本月申领单', value: '-', color: 'text-orange-500' },
  { label: '库存总量', value: '-', color: 'text-green-600' },
  { label: '待办审批', value: '-', color: 'text-red-500' }
])

/**
 * 报表类型（与后端 ReportTypeEnum 对齐）
 */
const REPORT_TYPES: Record<number, string> = {
  1: '项目成本汇总',
  2: '材料消耗明细',
  3: '收付款台账'
}
const getReportTypeLabel = (t: number) => REPORT_TYPES[t] ?? `类型${t}`

/**
 * 任务状态（与后端 ReportJobStatusEnum 对齐）
 *
 * 0 等待中 / 1 执行中 / 2 已完成 / 3 失败
 * 注意：报表是异步任务——用户点「生成」后不是同步等待，
 * 而是落到任务表由 XXL-Job 分片执行，所以页面要能轮询状态。
 */
const getJobStatusLabel = (s: number) => {
  const map: Record<number, string> = { 0: '等待中', 1: '执行中', 2: '已完成', 3: '失败' }
  return map[s] ?? `状态${s}`
}
const getJobStatusTag = (s: number) => {
  const map: Record<number, any> = { 0: 'info', 1: 'warning', 2: 'success', 3: 'danger' }
  return map[s] ?? 'info'
}

const getJobs = async () => {
  jobLoading.value = true
  try {
    const data = await request.get({ url: '/buildcloud-report/report-job/page', params: jobParams })
    jobList.value = data.list || []
    jobTotal.value = data.total || 0
  } catch {
    // 报表服务可能未启动，静默降级为「无数据」而不是报错打断页面
    jobList.value = []
    jobTotal.value = 0
  } finally {
    jobLoading.value = false
  }
}

const openCreateJob = async () => {
  try {
    const { value } = await message.prompt('请输入报表类型（1=项目成本 2=材料消耗 3=收付款）', '新建报表任务')
    if (!value) {
      return
    }
    await request.post({
      url: '/buildcloud-report/report-job/create',
      data: { reportType: Number(value) }
    })
    message.success('任务已创建，稍后刷新查看进度')
    await getJobs()
  } catch {}
}

const handleDownload = (url: string) => {
  window.open(url, '_blank')
}

onMounted(() => {
  getJobs()
})
</script>
