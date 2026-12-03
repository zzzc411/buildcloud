import request from '@/config/axios'

/**
 * 物料分类 VO
 *
 * 后端：MaterialCategoryController
 */
export interface MaterialCategoryVO {
  id: number
  parentId: number
  name: string
  code: string
  sort: number
  status: number
}

/**
 * 物料 VO
 *
 * 后端：MaterialController
 */
export interface MaterialVO {
  id: number
  code: string
  name: string
  categoryId: number
  categoryName: string
  spec: string
  unit: string
  price: number
  status: number
  remark: string
}

/**
 * 供应商 VO
 *
 * 后端：SupplierController
 */
export interface SupplierVO {
  id: number
  name: string
  contactName: string
  contactPhone: string
  address: string
  status: number
}

/**
 * 申领单 VO
 *
 * 后端：RequisitionController
 *
 * 注意 status 的含义（与后端 RequisitionStatusEnum 对齐）：
 *   0 草稿 / 1 审批中 / 2 已扣减 / 3 已驳回 / 4 已取消
 */
export interface RequisitionVO {
  id: number
  reqNo: string
  projectId: number
  projectName: string
  applicantId: number
  applicantName: string
  status: number
  reqDate: string
  remark: string
  items: RequisitionItemVO[]
  createTime: string
}

export interface RequisitionItemVO {
  id: number
  requisitionId: number
  materialId: number
  materialName: string
  quantity: number
  unit: string
}

/**
 * 库存 VO
 *
 * 后端：StockController
 */
export interface StockVO {
  id: number
  projectId: number
  projectName: string
  materialId: number
  materialName: string
  availableQty: number
  lockedQty: number
  unit: string
}

// ==================== 物料分类 ====================

export const getMaterialCategoryList = async (params?: any) => {
  return await request.get({ url: '/buildcloud-material/category/list', params })
}

// ==================== 物料 ====================

export const getMaterialPage = async (params: any) => {
  return await request.get({ url: '/buildcloud-material/material/page', params })
}

export const getMaterial = async (id: number) => {
  return await request.get({ url: '/buildcloud-material/material/get', params: { id } })
}

export const createMaterial = async (data: MaterialVO) => {
  return await request.post({ url: '/buildcloud-material/material/create', data })
}

export const updateMaterial = async (data: MaterialVO) => {
  return await request.put({ url: '/buildcloud-material/material/update', data })
}

export const deleteMaterial = async (id: number) => {
  return await request.delete({ url: '/buildcloud-material/material/delete', params: { id } })
}

// ==================== 供应商 ====================

export const getSupplierPage = async (params: any) => {
  return await request.get({ url: '/buildcloud-material/supplier/page', params })
}

export const createSupplier = async (data: SupplierVO) => {
  return await request.post({ url: '/buildcloud-material/supplier/create', data })
}

export const updateSupplier = async (data: SupplierVO) => {
  return await request.put({ url: '/buildcloud-material/supplier/update', data })
}

export const deleteSupplier = async (id: number) => {
  return await request.delete({ url: '/buildcloud-material/supplier/delete', params: { id } })
}

// ==================== 申领 ====================

export const getRequisitionPage = async (params: any) => {
  return await request.get({ url: '/buildcloud-material/requisition/page', params })
}

export const getRequisition = async (id: number) => {
  return await request.get({ url: '/buildcloud-material/requisition/get', params: { id } })
}

/**
 * 创建申领单（草稿）
 *
 * 后端：POST /buildcloud-material/requisition/create
 */
export const createRequisition = async (data: any) => {
  return await request.post({ url: '/buildcloud-material/requisition/create', data })
}

/**
 * 提交申领单
 *
 * 后端：POST /buildcloud-material/requisition/submit?id=
 *
 * 这是整个系统性能最关键的一个接口：
 *   V1 走行锁同步扣减，V2 走 Lua 预扣 + 事务消息异步扣减。
 * 用哪个由后端配置 buildcloud.material.requisition-mode 决定，前端无感知。
 */
export const submitRequisition = async (id: number) => {
  return await request.post({ url: '/buildcloud-material/requisition/submit', params: { id } })
}

/**
 * 作废申领单
 *
 * 后端不提供物理删除：申领单是带审批链的业务单据，只能作废（cancel）保留痕迹，
 * 否则会破坏库存流水的可追溯性。原 deleteRequisition 调用的 /requisition/delete
 * 在后端从未实现，会一直返回 404。
 */
export const cancelRequisition = async (id: number) => {
  return await request.post({ url: '/buildcloud-material/requisition/cancel', params: { id } })
}

// ==================== 库存 ====================

export const getStockPage = async (params: any) => {
  return await request.get({ url: '/buildcloud-material/stock/page', params })
}

/**
 * 获取库存流水
 *
 * 后端：StockController 的日志查询（biz_type: 1 入库 / 2 申领 / 3 退回 / 4 冲正）
 */
export const getStockLogPage = async (params: any) => {
  return await request.get({ url: '/buildcloud-material/stock/stock-log/page', params })
}

/**
 * 触发库存对账
 *
 * 后端：StockReconcileController
 *
 * 对账检测三类差异（D1 预扣未落库 / D2 落库未扣预扣 / D3 数量不符），
 * 演示时可以手动触发，观察日志与修复结果。
 */
export const triggerReconcile = async () => {
  return await request.post({ url: '/buildcloud-material/stock/reconcile/trigger' })
}
