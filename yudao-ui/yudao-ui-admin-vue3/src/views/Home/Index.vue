<template>
  <div class="p-16px">
    <!-- 欢迎区 -->
    <el-card shadow="never" class="mb-16px">
      <div class="flex items-center justify-between">
        <div>
          <div class="text-22px font-bold text-gray-800">
            {{ greeting }}，{{ userStore.getUser.nickname }}
          </div>
          <div class="mt-8px text-14px text-gray-500">
            欢迎使用「筑云」建筑工程项目管理系统
          </div>
        </div>
        <el-tag type="success" size="large">系统运行中</el-tag>
      </div>
    </el-card>

    <!-- 业务域快捷入口 -->
    <el-row :gutter="16" class="mb-16px">
      <el-col v-for="entry in quickEntries" :key="entry.title" :span="6">
        <el-card shadow="hover" class="cursor-pointer h-full" @click="handleJump(entry.path)">
          <div class="flex items-center gap-12px">
            <div
              class="flex h-48px w-48px flex-none items-center justify-center rounded-8px"
              :style="{ background: entry.bg }"
            >
              <Icon :icon="entry.icon" :size="24" :color="entry.color" />
            </div>
            <div class="min-w-0">
              <div class="text-15px font-bold text-gray-800">{{ entry.title }}</div>
              <div class="mt-4px text-12px text-gray-500">{{ entry.desc }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 系统信息与技术栈 -->
    <el-row :gutter="16">
      <el-col :span="14">
        <el-card shadow="never">
          <template #header>
            <span class="font-bold">技术栈</span>
          </template>
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="后端框架">Spring Cloud 2025 + Spring Boot 3.5</el-descriptions-item>
            <el-descriptions-item label="JDK">OpenJDK 17</el-descriptions-item>
            <el-descriptions-item label="服务治理">Nacos 3.0</el-descriptions-item>
            <el-descriptions-item label="数据库">MySQL 8.4 + PostgreSQL 17 (pgvector)</el-descriptions-item>
            <el-descriptions-item label="缓存">Redis 7.4（Lua 原子预扣）</el-descriptions-item>
            <el-descriptions-item label="消息队列">RocketMQ 5.3（事务消息）</el-descriptions-item>
            <el-descriptions-item label="分布式事务">Seata 2.6（AT 模式）</el-descriptions-item>
            <el-descriptions-item label="工作流">Flowable 8.0</el-descriptions-item>
            <el-descriptions-item label="前端">Vue 3 + TypeScript + Element Plus</el-descriptions-item>
            <el-descriptions-item label="AI 能力">通义千问（Embedding + Rerank + Chat）</el-descriptions-item>
          </el-descriptions>
        </el-card>
      </el-col>

      <el-col :span="10">
        <el-card shadow="never">
          <template #header>
            <span class="font-bold">项目信息</span>
          </template>
          <el-descriptions :column="1" border size="small">
            <el-descriptions-item label="项目代号">筑云（BuildCloud）</el-descriptions-item>
            <el-descriptions-item label="开发者">周梓聪</el-descriptions-item>
            <el-descriptions-item label="代码仓库">
              <el-link
                type="primary"
                :underline="false"
                href="https://github.com/zzzc411/buildcloud"
                target="_blank"
              >
                github.com/zzzc411/buildcloud
              </el-link>
            </el-descriptions-item>
            <el-descriptions-item label="服务数量">8 个（4 基座 + 4 自研）</el-descriptions-item>
            <el-descriptions-item label="业务域">项目 / 合同 / 材料 / 报表 / AI</el-descriptions-item>
          </el-descriptions>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script lang="ts" setup>
import { useUserStore } from '@/store/modules/user'

defineOptions({ name: 'Home' })

const { push } = useRouter()
const userStore = useUserStore()

/**
 * 按时段问候
 *
 * 纯前端计算，不需要请求接口——首页要快，
 * 不为了一句问候语多一次网络往返。
 */
const greeting = computed(() => {
  const hour = new Date().getHours()
  if (hour < 6) {
    return '夜深了'
  }
  if (hour < 12) {
    return '早上好'
  }
  if (hour < 14) {
    return '中午好'
  }
  if (hour < 18) {
    return '下午好'
  }
  return '晚上好'
})

/**
 * 业务域快捷入口
 *
 * 路径与后端下发的菜单 path 保持一致，
 * 这样点进去能命中同一个路由（菜单高亮也正确）。
 */
const quickEntries = [
  {
    title: '项目管理',
    desc: '立项、里程碑、成员',
    icon: 'ep:office-building',
    path: '/buildcloud-project/project',
    bg: '#e8f3ff',
    color: '#2b7cd3'
  },
  {
    title: '材料申领',
    desc: 'Lua 预扣 + 事务消息',
    icon: 'ep:document-add',
    path: '/buildcloud-material/requisition',
    bg: '#fff1e8',
    color: '#e67700'
  },
  {
    title: '库存查询',
    desc: '预扣结果与对账',
    icon: 'ep:box',
    path: '/buildcloud-material/stock',
    bg: '#e8f9f0',
    color: '#0ca678'
  },
  {
    title: '报表看板',
    desc: '异步导出与汇总',
    icon: 'ep:data-analysis',
    path: '/buildcloud-report/dashboard',
    bg: '#f3e8ff',
    color: '#7048e8'
  }
]

const handleJump = (path: string) => {
  push(path)
}
</script>
