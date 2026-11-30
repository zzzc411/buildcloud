package com.buildcloud.material.controller.rpc.report;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.tenant.core.context.TenantContextHolder;
import cn.iocoder.yudao.framework.tenant.core.util.TenantUtils;
import com.buildcloud.material.api.report.MaterialReportApi;
import com.buildcloud.material.api.report.dto.MaterialConsumeQueryCondDTO;
import com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO;
import com.buildcloud.material.dal.mysql.report.MaterialReportSourceMapper;
import com.buildcloud.material.enums.ApiConstants;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * 材料消耗数据源 RPC 接口的实现（**只读**，plan-w6 Phase 3）
 *
 * ========== 边界（与 project 侧 {@code ProjectReportRpcController} 同一口径） ==========
 *
 * 1. {@code controller.rpc.**} 包路径 → URL 为 {@code /rpc-api/buildcloud-material/report/**}，
 *    不经 {@code /admin-api}、无管理端鉴权（内网调用）；放错包会让 Feign 路径对不上（R-9 同源）；
 * 2. limit 硬截断到 {@link #MAX_LIMIT}（5000）——防止调用方一次拉爆 material 的堆；
 *    截断不报错：调用方本来就分批拉，截断只是多跑几轮；
 * 3. 空 body 兜底成空条件（语义 = 不限项目/物料/时间）；
 * 4. 无租户头兜底为全局租户（单租户部署），与 {@code ProjectCostRpcController}、
 *    {@code ProjectReportRpcController} 完全一致——导出任务由 XXL-Job 触发，不带请求头。
 *
 * ========== 与 w6p2-sharding 的关系（并行 worker，写作用域不重叠） ==========
 *
 * 本类是**新增文件**，不修改 {@code StockController} / {@code StockLogMapper} / 分片配置。
 * 若 W6-P2 的 ShardingSphere 生效，本查询会按 project_id 路由（带项目条件时）；
 * 不带项目条件时是广播查询，由 limit 与报表侧分片保证不会一次扫全表。
 *
 * @author buildcloud
 */
@RestController
@Validated
@Slf4j
public class MaterialReportRpcController implements MaterialReportApi {

    /**
     * 单次拉取行数上限（与 project 侧、报表侧"每批 5000 行"对齐）
     */
    static final int MAX_LIMIT = 5000;

    @Resource
    private MaterialReportSourceMapper materialReportSourceMapper;

    @Override
    @PostMapping(ApiConstants.PREFIX + "/report/material-consume/page")
    public CommonResult<List<MaterialConsumeReportRowDTO>> getMaterialConsumePage(
            @RequestBody(required = false) MaterialConsumeQueryCondDTO cond) {
        MaterialConsumeQueryCondDTO effective = cond == null ? new MaterialConsumeQueryCondDTO() : cond;
        int limit = limitOf(effective);
        Long tenantId = TenantContextHolder.getTenantId();
        final Long finalTenantId = tenantId == null ? TenantUtils.GLOBAL_TENANT_ID : tenantId;
        List<MaterialConsumeReportRowDTO> rows = TenantUtils.execute(finalTenantId,
                () -> materialReportSourceMapper.selectMaterialConsumePage(effective, limit));
        log.debug("[getMaterialConsumePage][返回 {} 行 tenantId={} projectId={}]",
                rows == null ? 0 : rows.size(), finalTenantId, effective.getProjectId());
        return success(rows);
    }

    /**
     * 计算生效 limit（截断到 {@link #MAX_LIMIT}）
     *
     * @param cond 条件（非 null）
     * @return 生效 limit
     */
    static int limitOf(MaterialConsumeQueryCondDTO cond) {
        int limit = cond.effectiveLimit();
        if (limit > MAX_LIMIT) {
            log.warn("[limitOf][调用方请求 limit={} 超过单次上限 {}，已截断]", limit, MAX_LIMIT);
            return MAX_LIMIT;
        }
        return limit;
    }

}
