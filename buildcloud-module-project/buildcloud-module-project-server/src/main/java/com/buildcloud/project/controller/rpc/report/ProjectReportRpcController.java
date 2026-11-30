package com.buildcloud.project.controller.rpc.report;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.tenant.core.context.TenantContextHolder;
import cn.iocoder.yudao.framework.tenant.core.util.TenantUtils;
import com.buildcloud.project.api.report.ProjectReportApi;
import com.buildcloud.project.api.report.dto.PaymentReportRowDTO;
import com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO;
import com.buildcloud.project.api.report.dto.ReportQueryCondDTO;
import com.buildcloud.project.dal.mysql.report.ReportSourceMapper;
import com.buildcloud.project.enums.ApiConstants;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * 报表数据源 RPC 接口的实现（**只读**，plan-w6 Phase 3）
 *
 * ========== 包路径与 URL（同 ProjectCostRpcController 的口径，别放错） ==========
 *
 * {@code controller.rpc.**} → 不加 {@code /admin-api} 前缀，路径自带
 * {@code /rpc-api/buildcloud-project/report/**}；内网调用、无管理端鉴权。
 * 放到 {@code controller.admin} 下会让 URL 变成 {@code /admin-api/rpc-api/...}，
 * 与 Feign 声明的路径对不上（R-9 同源问题）。
 *
 * ========== 三个必须写对的边界（评审关注点） ==========
 *
 * 1. **limit 上限保护**：调用方传多少就查多少，等于把"拉爆提供方内存"的开关交给了别人。
 *    这里硬性截断到 {@link #MAX_LIMIT}；截断而不报错，是因为调用方（报表中心）本来就是分批拉，
 *    截断只会让批次变小、多跑几轮，不会出错；报错反而会让一次导出整体失败。
 * 2. **无租户头兜底**：与 {@code ProjectCostRpcController} 完全一致的理由——
 *    导出任务由 XXL-Job 触发，{@code TenantContextHolder} 里没有租户时，
 *    {@code TenantRequestInterceptor} 不会加 {@code tenant-id} 头，这里不兜底会 NPE
 *    （{@code getRequiredTenantId}）。本系统是单租户部署，"无头 = 租户 0"是正确的业务语义。
 * 3. **空 body 保护**：{@code cond} 为 null 时不能直接 NPE；空条件语义即"不限项目/时间"，
 *    是合法的报表需求，安全边界由 {@link #MAX_LIMIT} 与调用方的分片共同承担
 *    （见 docs/architecture/design-async-report.md「安全」一节）。
 *
 * ========== 为什么不在本类做聚合 ==========
 *
 * 聚合口径（四舍五入、按类型分组、跨分片求和）是**报表域的职责**，必须在报表侧可单测。
 * 这里只做"取数据 + 保护"，一旦这里开始 SUM，口径就会分裂成两份（见
 * {@link ProjectReportApi} 类注释里的 A/B 方案对比）。
 *
 * @author buildcloud
 */
@RestController
@Validated
@Slf4j
public class ProjectReportRpcController implements ProjectReportApi {

    /**
     * 单次拉取的行数上限
     *
     * 5000 行 × 8 列的小对象，峰值内存约几 MB；同时它与报表侧"每批 5000 行写 Excel"对齐，
     * 一个批次一次 RPC，不做二次缓冲。
     */
    static final int MAX_LIMIT = 5000;

    @Resource
    private ReportSourceMapper reportSourceMapper;

    @Override
    @PostMapping(ApiConstants.PREFIX + "/report/project-cost/page")
    public CommonResult<List<ProjectCostReportRowDTO>> getProjectCostPage(@RequestBody(required = false) ReportQueryCondDTO cond) {
        ReportQueryCondDTO effective = normalize(cond);
        int limit = limitOf(effective);
        return inTenantContext(() -> reportSourceMapper.selectProjectCostPage(effective, limit), "project-cost");
    }

    @Override
    @PostMapping(ApiConstants.PREFIX + "/report/payment/page")
    public CommonResult<List<PaymentReportRowDTO>> getPaymentPage(@RequestBody(required = false) ReportQueryCondDTO cond) {
        ReportQueryCondDTO effective = normalize(cond);
        int limit = limitOf(effective);
        return inTenantContext(() -> reportSourceMapper.selectPaymentPage(effective, limit), "payment");
    }

    /**
     * 计算生效 limit（截断到 {@link #MAX_LIMIT}）
     *
     * @param cond 条件（非 null）
     * @return 生效 limit
     */
    static int limitOf(ReportQueryCondDTO cond) {
        int limit = cond.effectiveLimit();
        if (limit > MAX_LIMIT) {
            log.warn("[limitOf][调用方请求 limit={} 超过单次上限 {}，已截断]", limit, MAX_LIMIT);
            return MAX_LIMIT;
        }
        return limit;
    }

    /**
     * 空 body 兜底（null → 空条件对象）
     *
     * @param cond 原始条件
     * @return 非 null 条件
     */
    static ReportQueryCondDTO normalize(ReportQueryCondDTO cond) {
        return cond == null ? new ReportQueryCondDTO() : cond;
    }

    /**
     * 在"确定租户"的上下文里执行查询（无头兜底为全局租户，见类注释第 2 点）
     *
     * @param supplier 查询逻辑
     * @param scene    场景名（日志用）
     * @param <T>      明细行类型
     * @return 统一响应
     */
    private <T> CommonResult<List<T>> inTenantContext(Supplier<List<T>> supplier, String scene) {
        Long tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) {
            tenantId = TenantUtils.GLOBAL_TENANT_ID;
        }
        final Long finalTenantId = tenantId;
        // TenantUtils.execute 的重载签名是 Runnable / Callable，没有 Supplier；
        // Callable 需要处理受检异常，用 lambda 转一下即可（查询不抛受检异常）
        List<T> rows;
        try {
            rows = TenantUtils.execute(finalTenantId, (java.util.concurrent.Callable<List<T>>) supplier::get);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            // Callable 声明了 throws Exception，实际不会走到这里；包成运行时异常保持方法签名干净
            throw new IllegalStateException("报表数据源查询失败: " + scene, e);
        }
        if (rows == null) {
            rows = Collections.emptyList();
        }
        log.debug("[inTenantContext][报表数据源 {} 返回 {} 行 tenantId={}]", scene, rows.size(), finalTenantId);
        return success(rows);
    }

}
