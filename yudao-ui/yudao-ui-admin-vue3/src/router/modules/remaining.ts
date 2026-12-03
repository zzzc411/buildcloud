import { Layout } from '@/utils/routerHelper'

/**
 * 不需要菜单的常驻路由
 *
 * 为什么单独一个文件：菜单里能点到的页面由后端「菜单管理」下发，
 * 而这些页面**不该出现在菜单里**——比如登录页、错误页、
 * 「详情页」（从列表点进去的，没有独立菜单项）。
 *
 * W8 裁剪说明：上游此文件包含 20 多个业务模块的路由（crm/erp/mall/mes 等），
 * 已随 views 目录一起清理。保留下来的都是本项目实际用得上的页面。
 */
const remainingRouter: AppRouteRecordRaw[] = [
  // ========== 登录与错误页 ==========
  {
    path: '/redirect',
    component: Layout,
    name: 'RedirectRoot',
    // meta 是 AppRouteRecordRaw 的必填字段（类型定义要求），
    // 父级路由本身不显示在菜单里，但仍需给出 meta
    meta: { hidden: true },
    children: [
      {
        path: '/redirect/:path(.*)',
        name: 'Redirect',
        component: () => import('@/views/Redirect/Redirect.vue'),
        meta: { hidden: true }
      }
    ]
  },
  {
    path: '/login',
    name: 'Login',
    component: () => import('@/views/Login/Login.vue'),
    meta: { hidden: true, title: '登录' }
  },
  {
    path: '/403',
    name: 'NoAccess',
    component: () => import('@/views/Error/403.vue'),
    meta: { hidden: true }
  },
  {
    path: '/404',
    name: 'NoFound',
    component: () => import('@/views/Error/404.vue'),
    meta: { hidden: true }
  },
  {
    path: '/500',
    name: 'Error',
    component: () => import('@/views/Error/500.vue'),
    meta: { hidden: true }
  },

  // ========== 首页 ==========
  {
    path: '/',
    component: Layout,
    name: 'Home',
    redirect: '/index',
    meta: { hidden: true },
    children: [
      {
        path: 'index',
        name: 'Index',
        component: () => import('@/views/Home/Index.vue'),
        meta: { hidden: true, title: '首页', affix: true, noCache: false }
      }
    ]
  },

  // ========== 个人中心 ==========
  {
    path: '/user',
    component: Layout,
    name: 'UserInfo',
    meta: { hidden: true },
    children: [
      {
        path: 'profile',
        name: 'Profile',
        component: () => import('@/views/Profile/Index.vue'),
        meta: { hidden: true, title: '个人中心', canTo: true, icon: 'ep:avatar' }
      },
      {
        path: 'notify-message',
        name: 'MyNotifyMessage',
        component: () => import('@/views/system/notify/my/index.vue'),
        meta: { hidden: true, title: '我的站内信', canTo: true, icon: 'ep:message' }
      }
    ]
  },

  // ========== 字典数据（从字典管理点进来）==========
  {
    path: '/dict',
    component: Layout,
    name: 'dict',
    meta: { hidden: true },
    children: [
      {
        path: 'type/data/:dictType',
        name: 'SystemDictData',
        component: () => import('@/views/system/dict/data/index.vue'),
        meta: { title: '字典数据', icon: '', noCache: true, activeMenu: '/system/dict' }
      }
    ]
  },

  // ========== 定时任务日志 ==========
  {
    path: '/job',
    component: Layout,
    name: 'JobL',
    meta: { hidden: true },
    children: [
      {
        path: 'job-log',
        name: 'InfraJobLog',
        component: () => import('@/views/infra/job/logger/index.vue'),
        meta: { hidden: true, title: '调度日志', noCache: true, activeMenu: '/infra/job' }
      }
    ]
  },

  // ========== BPM 工作流（从菜单进入的详情页）==========
  {
    path: '/bpm',
    component: Layout,
    name: 'bpm',
    meta: { hidden: true },
    children: [
      {
        path: 'manager/form/edit',
        name: 'BpmFormEditor',
        component: () => import('@/views/bpm/form/editor/index.vue'),
        meta: { hidden: true, title: '流程表单-编辑', noCache: true, activeMenu: '/bpm/manager/form' }
      },
      {
        path: 'process-instance/detail',
        name: 'BpmProcessInstanceDetail',
        component: () => import('@/views/bpm/processInstance/detail/index.vue'),
        meta: {
          hidden: true,
          title: '流程详情',
          noCache: true,
          activeMenu: '/bpm/task/my'
        }
      },
      {
        path: 'process-instance/report',
        name: 'BpmProcessInstanceReport',
        component: () => import('@/views/bpm/processInstance/report/index.vue'),
        meta: { hidden: true, title: '流程报表', noCache: true, activeMenu: '/bpm/task/my' }
      }
    ]
  },

  // ========== 【自研】项目域 ==========
  {
    path: '/project',
    component: Layout,
    name: 'ProjectRoot',
    meta: { hidden: true },
    children: [
      {
        path: 'project/detail/:id',
        name: 'ProjectDetail',
        component: () => import('@/views/project/project/ProjectDetail.vue'),
        meta: { hidden: true, title: '项目详情', noCache: true, activeMenu: '/project/project' }
      }
    ]
  },

  // ========== 【自研】材料域 ==========
  {
    path: '/material',
    component: Layout,
    name: 'MaterialRoot',
    meta: { hidden: true },
    children: [
      {
        path: 'requisition/detail/:id',
        name: 'RequisitionDetail',
        component: () => import('@/views/material/requisition/RequisitionDetail.vue'),
        meta: { hidden: true, title: '申领单详情', noCache: true, activeMenu: '/material/requisition' }
      }
    ]
  },

  // ========== 兜底 404（必须放最后）==========
  {
    path: '/:pathMatch(.*)*',
    name: '',
    component: () => import('@/views/Error/404.vue'),
    meta: { hidden: true }
  }
]

export default remainingRouter
