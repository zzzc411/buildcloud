import request from '@/config/axios'

/**
 * 项目 VO
 *
 * 与后端 `com.buildcloud.project.controller.admin.project.vo.ProjectRespVO` 对齐。
 * 没有使用代码生成器，所以字段手写——好处是能只保留界面上真正用到的字段，
 * 坏处是后端加字段时要同步维护（已在下方注明后端来源，便于对照）。
 */
export interface ProjectVO {
  id: number
  projectNo: string
  projectName: string
  projectType: number
  status: number
  contractAmount: number
  startDate: string
  endDate: string
  managerId: number
  managerName: string
  deptId: number
  remark: string
  createTime: string
}

/**
 * 获取项目分页
 *
 * 后端：GET /buildcloud-project/project/page
 */
export const getProjectPage = async (params: any) => {
  return await request.get({ url: '/buildcloud-project/project/page', params })
}

/**
 * 获取项目详情
 *
 * 后端：GET /buildcloud-project/project/get?id=
 */
export const getProject = async (id: number) => {
  return await request.get({ url: '/buildcloud-project/project/get', params: { id } })
}

/**
 * 创建项目
 *
 * 后端：POST /buildcloud-project/project/create
 */
export const createProject = async (data: ProjectVO) => {
  return await request.post({ url: '/buildcloud-project/project/create', data })
}

/**
 * 更新项目
 *
 * 后端：PUT /buildcloud-project/project/update
 */
export const updateProject = async (data: ProjectVO) => {
  return await request.put({ url: '/buildcloud-project/project/update', data })
}

/**
 * 删除项目
 *
 * 后端：DELETE /buildcloud-project/project/delete?id=
 */
export const deleteProject = async (id: number) => {
  return await request.delete({ url: '/buildcloud-project/project/delete', params: { id } })
}

/**
 * 批量删除项目
 *
 * 后端：DELETE /buildcloud-project/project/delete-list?ids=
 */
export const deleteProjectList = async (ids: number[]) => {
  return await request.delete({
    url: '/buildcloud-project/project/delete-list',
    params: { ids: ids.join(',') }
  })
}

/**
 * 更新项目状态
 *
 * 后端：PUT /buildcloud-project/project/update-status
 */
export const updateProjectStatus = async (data: { id: number; status: number }) => {
  return await request.put({ url: '/buildcloud-project/project/update-status', data })
}

/**
 * 获取可选的下一个状态
 *
 * 后端：GET /buildcloud-project/project/list-next-status?status=
 *
 * 为什么需要它：项目状态是有向流转（草案→审批中→执行中→已完成），
 * 不是自由选择。前端只让用户看到「当前状态能去哪」，避免提交非法流转。
 */
export const getNextStatusList = async (status: number) => {
  return await request.get({
    url: '/buildcloud-project/project/list-next-status',
    params: { status }
  })
}
