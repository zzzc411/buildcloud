package com.buildcloud.report.service.export;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.material.api.report.MaterialReportApi;
import com.buildcloud.material.api.report.dto.MaterialConsumeQueryCondDTO;
import com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO;
import com.buildcloud.project.api.report.ProjectReportApi;
import com.buildcloud.project.api.report.dto.PaymentReportRowDTO;
import com.buildcloud.project.api.report.dto.ProjectCostReportRowDTO;
import com.buildcloud.project.api.report.dto.ReportQueryCondDTO;
import com.buildcloud.report.enums.ErrorCodeConstants;
import com.buildcloud.report.enums.ReportTypeEnum;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import com.buildcloud.report.service.job.ReportQueryParamsParser;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 三类报表的数据源实现（经 RPC 从 project / material 取明细，**不直连别人的库**）
 *
 * ========== 为什么一个类里放三个实现，而不是三个类 ==========
 *
 * 三个数据源的"取数骨架"完全一样：游标分页 + 到末尾返回 null + 失败抛 ServiceException。
 * 差异只在「调哪个 RPC」「游标字段叫什么」「Excel 有哪些列」。拆成三个类会出现三份
 * 各自维护的游标推进代码——最危险的是某一份把 {@code if (page.isEmpty())} 写成"结束"，
 * 于是那类报表在遇到空项目时会静默少行（见 {@link ReportDataSource.BatchIterator} 类注释）。
 * 放在一起、共用一个 {@link AbstractCursorIterator}，这类偏差就不可能只有一处。
 *
 * ========== 分片（XXL-Job 分片广播）如何影响取数 ==========
 *
 * 分片在**项目维度**切：执行器先把项目列表按 {@code floorMod(projectId, shardTotal) == shardIndex}
 * 过滤出自己负责的项目，再对每个项目串行拉明细。因此：
 * <ul>
 *   <li>每一片只处理自己那部分项目 → 片与片之间**无重复、无遗漏**（项目是划分的完备集）；</li>
 *   <li>{@code projectId} 一定被下推到数据源 → material 侧的分片表（bc_stock_log 按 project_id 分片）
 *       能路由到单个分片，不会广播；</li>
 *   <li>某片失败不影响其它片，重试时按 {@code progress} 跳过已完成片。</li>
 * </ul>
 * 若任务是"全量"（不传 projectId），则分片退化为按项目哈希过滤——依然是从项目维度切，
 * 只是切的是"全部项目"这个集合。
 *
 * ========== 出错必须抛，不能吞 ==========
 *
 * 数据源 RPC 返回 {@code code != 0} 时抛 {@link ErrorCodeConstants#REPORT_DATA_SOURCE_RPC_FAIL}。
 * 若吞成"返回空批"，导出会生成一个**半截文件并标记成功**——这是本 Phase 最想避免的静默缺陷
 * （lessons L3-10 同源：HTTP 200 + body 失败码必须当失败处理）。
 *
 * @author buildcloud
 */
@Component
@Slf4j
public class RpcReportDataSourceFactory {

    @Resource
    private ProjectReportApi projectReportApi;

    @Resource
    private MaterialReportApi materialReportApi;

    @Resource
    private ReportJobProperties reportJobProperties;

    /**
     * 按报表类型取数据源
     *
     * @param reportType 报表类型
     * @return 数据源
     */
    public ReportDataSource get(ReportTypeEnum reportType) {
        if (reportType == null) {
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_TYPE_UNSUPPORTED);
        }
        switch (reportType) {
            case PROJECT_COST:
                return new ProjectCostDataSource();
            case MATERIAL_CONSUME:
                return new MaterialConsumeDataSource();
            case PAYMENT:
                return new PaymentDataSource();
            default:
                throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_JOB_TYPE_UNSUPPORTED);
        }
    }

    // ==================================================================================
    // 公共骨架
    // ==================================================================================

    /**
     * 游标迭代器骨架（子类只需实现"拉一页"）
     *
     * 模板方法把三条**必须一致**的语义固定下来，各数据源无法写歪：
     * 1. {@code null} = 结束，**空列表 = 继续**（空项目不终止导出，见 {@link ReportDataSource.BatchIterator} 类注释）；
     * 2. 每页推进 (createTime, id) 游标，**不使用 OFFSET**（深翻页不退化）；
     * 3. RPC 失败抛 ServiceException（不吞成空批）。
     *
     * {@code emptyPages} 是**防御性上限**：若数据源因为某种原因反复返回空批（例如游标推进失效），
     * 不加上限就是一个死循环——在 XXL-Job 里表现为"该分片永远不结束"。
     * 连续 {@link #MAX_CONSECUTIVE_EMPTY_PAGES} 次空批即判定异常并抛出，宁可失败也不静默挂死。
     *
     * 可见性为 {@code public}：契约测试（{@code CursorIteratorContractTest}）与将来的自定义数据源
     * 都要能继承它——包内可见会让测试类只能落在同一包内（可行但脆弱），
     * 而"空批 vs 结束"这条契约值得被任何实现复用。
     */
    public abstract class AbstractCursorIterator implements ReportDataSource.BatchIterator {

        /**
         * 连续空批上限（正常实现不会出现连续空批：空批之后要么有数据、要么返回 null 结束）
         */
        public static final int MAX_CONSECUTIVE_EMPTY_PAGES = 3;

        /**
         * 已取出的总行数
         */
        protected int fetched;

        /**
         * 是否已到末尾（避免末页之后继续发起 RPC）
         */
        protected boolean finished;

        /**
         * 连续空批计数（防御死循环）
         */
        private int consecutiveEmptyPages;

        @Override
        public int fetchedRows() {
            return fetched;
        }

        @Override
        public List<?> nextBatch() {
            if (finished) {
                return null;
            }
            List<?> batch = fetchNext();
            if (batch == null) {
                finished = true;
                return null;
            }
            if (batch.isEmpty()) {
                // 空批：**不结束**，继续取（可能是某个项目没有数据）
                if (++consecutiveEmptyPages > MAX_CONSECUTIVE_EMPTY_PAGES) {
                    throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_DATA_SOURCE_RPC_EMPTY);
                }
                return batch;
            }
            consecutiveEmptyPages = 0;
            fetched += batch.size();
            return batch;
        }

        /**
         * 取下一页数据（子类实现）
         *
         * @return 行列表（空列表 = 这一页没有行但可能还有）；{@code null} 表示确定结束
         */
        protected abstract List<?> fetchNext();

        /**
         * 每批行数（模板方法的默认实现：取配置里的 batchSize）
         *
         * 保护：{@code reportJobProperties} 为空（纯对象场景，如契约测试直接 new 出工厂）或
         * 配置值非法时回落到 1——**绝不能让 batchSize 变成 0**：
         * 子类里 {@code rows.size() < batchSize} 会永远不成立，于是永远不返回 null，
         * 表现为"上一页之后还能继续取"，在某些数据源上就是死循环。
         *
         * @return 生效的批大小（≥1）
         */
        protected int batchSize() {
            if (reportJobProperties == null) {
                return 1;
            }
            return Math.max(1, reportJobProperties.getBatchSize());
        }
    }

    /**
     * 项目成本数据源（project 服务 bc_project_cost）
     */
    class ProjectCostDataSource implements ReportDataSource {

        @Override
        public BatchIterator open(Long projectId) {
            return new AbstractCursorIterator() {

                private final ReportQueryCondDTO cond = new ReportQueryCondDTO();

                private boolean inited;

                @Override
                protected List<?> fetchNext() {
                    if (!inited) {
                        cond.setProjectId(projectId);
                        inited = true;
                    }
                    cond.setLimit(batchSize());
                    CommonResult<List<ProjectCostReportRowDTO>> result =
                            projectReportApi.getProjectCostPage(cond);
                    List<ProjectCostReportRowDTO> rows = unwrap(result, "项目成本");
                    if (rows.isEmpty()) {
                        return Collections.emptyList();
                    }
                    ProjectCostReportRowDTO last = rows.get(rows.size() - 1);
                    cond.setLastCreateTime(last.getUpdateTime());
                    cond.setLastId(last.getId());
                    // 不足一批 = 已经拉完：明确返回 null 表示结束（避免多一轮空 RPC）
                    return rows.size() < batchSize() ? null : rows;
                }
            };
        }

        @Override
        public List<String> headers() {
            return Arrays.asList("成本归集编号", "项目编号", "成本类型", "累计金额(元)", "最后更新");
        }

        @Override
        public List<Object> toCells(Object row) {
            ProjectCostReportRowDTO dto = (ProjectCostReportRowDTO) row;
            return Arrays.asList(dto.getId(), dto.getProjectId(),
                    costTypeName(dto.getCostType()),
                    dto.getAmount() == null ? null : dto.getAmount().toPlainString(),
                    dto.getUpdateTime() == null ? null : dto.getUpdateTime().toString());
        }

        @Override
        public ReportTypeEnum reportType() {
            return ReportTypeEnum.PROJECT_COST;
        }

        @Override
        public String describe() {
            return "项目成本明细（project 服务 bc_project_cost）";
        }
    }

    /**
     * 材料消耗数据源（material 服务 bc_stock_log）
     */
    class MaterialConsumeDataSource implements ReportDataSource {

        @Override
        public BatchIterator open(Long projectId) {
            return new AbstractCursorIterator() {

                private final MaterialConsumeQueryCondDTO cond = new MaterialConsumeQueryCondDTO();

                private boolean inited;

                @Override
                protected List<?> fetchNext() {
                    if (!inited) {
                        cond.setProjectId(projectId);
                        inited = true;
                    }
                    cond.setLimit(batchSize());
                    CommonResult<List<MaterialConsumeReportRowDTO>> result =
                            materialReportApi.getMaterialConsumePage(cond);
                    List<MaterialConsumeReportRowDTO> rows = unwrap(result, "材料消耗");
                    if (rows.isEmpty()) {
                        return Collections.emptyList();
                    }
                    MaterialConsumeReportRowDTO last = rows.get(rows.size() - 1);
                    cond.setLastCreateTime(last.getCreateTime());
                    cond.setLastId(last.getId());
                    return rows.size() < batchSize() ? null : rows;
                }
            };
        }

        @Override
        public List<String> headers() {
            return Arrays.asList("流水编号", "项目编号", "物料编号", "业务类型", "业务单号", "变动数量", "流水时间");
        }

        @Override
        public List<Object> toCells(Object row) {
            MaterialConsumeReportRowDTO dto = (MaterialConsumeReportRowDTO) row;
            return Arrays.asList(dto.getId(), dto.getProjectId(), dto.getMaterialId(),
                    bizTypeName(dto.getBizType()), dto.getBizNo(),
                    dto.getQuantity() == null ? null : dto.getQuantity().toPlainString(),
                    dto.getCreateTime() == null ? null : dto.getCreateTime().toString());
        }

        @Override
        public ReportTypeEnum reportType() {
            return ReportTypeEnum.MATERIAL_CONSUME;
        }

        @Override
        public String describe() {
            return "材料消耗明细（material 服务 bc_stock_log）";
        }
    }

    /**
     * 收付款数据源（project 服务 bc_contract_payment_record）
     */
    class PaymentDataSource implements ReportDataSource {

        @Override
        public BatchIterator open(Long projectId) {
            return new AbstractCursorIterator() {

                private final ReportQueryCondDTO cond = new ReportQueryCondDTO();

                private boolean inited;

                @Override
                protected List<?> fetchNext() {
                    if (!inited) {
                        cond.setProjectId(projectId);
                        inited = true;
                    }
                    cond.setLimit(batchSize());
                    CommonResult<List<PaymentReportRowDTO>> result = projectReportApi.getPaymentPage(cond);
                    List<PaymentReportRowDTO> rows = unwrap(result, "收付款");
                    if (rows.isEmpty()) {
                        return Collections.emptyList();
                    }
                    PaymentReportRowDTO last = rows.get(rows.size() - 1);
                    cond.setLastCreateTime(last.getCreateTime());
                    cond.setLastId(last.getId());
                    return rows.size() < batchSize() ? null : rows;
                }
            };
        }

        @Override
        public List<String> headers() {
            return Arrays.asList("流水编号", "合同编号", "项目编号", "收付类型", "金额(元)", "审批单号", "收付日期");
        }

        @Override
        public List<Object> toCells(Object row) {
            PaymentReportRowDTO dto = (PaymentReportRowDTO) row;
            return Arrays.asList(dto.getId(), dto.getContractId(), dto.getProjectId(),
                    payTypeName(dto.getType()),
                    dto.getAmount() == null ? null : dto.getAmount().toPlainString(),
                    dto.getApprovalNo(),
                    dto.getPayDate() == null ? null : dto.getPayDate().toString());
        }

        @Override
        public ReportTypeEnum reportType() {
            return ReportTypeEnum.PAYMENT;
        }

        @Override
        public String describe() {
            return "收付款明细（project 服务 bc_contract_payment_record）";
        }
    }

    // ==================================================================================
    // 工具
    // ==================================================================================

    /**
     * 解包 RPC 响应（**失败必须抛**，理由见类注释）
     *
     * @param result 响应
     * @param scene  场景名（错误信息用）
     * @param <T>    行类型
     * @return 行列表（永不为 null）
     */
    <T> List<T> unwrap(CommonResult<List<T>> result, String scene) {
        if (result == null) {
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_DATA_SOURCE_RPC_EMPTY);
        }
        if (!CommonResult.isSuccess(result.getCode())) {
            log.error("[unwrap][{} 数据源返回失败 code={} msg={}]", scene, result.getCode(), result.getMsg());
            throw ServiceExceptionUtil.exception(ErrorCodeConstants.REPORT_DATA_SOURCE_RPC_FAIL);
        }
        return result.getData() == null ? new ArrayList<>() : result.getData();
    }

    /**
     * 成本类型 → 中文（与 ProjectCostTypeEnum 口径一致）
     *
     * 不直接依赖 project server 的枚举类：报表模块只依赖 project-api，枚举在 server 包里。
     * 若两边各写一份容易漂移，所以这里用 if 链并**只翻译已定义的值**，未知值原样输出数字
     * （原样输出比"未知"更有用——运维能拿数字去 code 里搜）。
     *
     * @param costType 成本类型
     * @return 中文名
     */
    static String costTypeName(Integer costType) {
        if (costType == null) {
            return "";
        }
        switch (costType) {
            case 1:
                return "材料成本";
            case 2:
                return "人工";
            case 3:
                return "机械";
            case 4:
                return "分包";
            case 5:
                return "其他";
            default:
                return String.valueOf(costType);
        }
    }

    /**
     * 流水业务类型 → 中文
     *
     * @param bizType 业务类型
     * @return 中文名
     */
    static String bizTypeName(Integer bizType) {
        if (bizType == null) {
            return "";
        }
        switch (bizType) {
            case 1:
                return "入库";
            case 2:
                return "申领扣减";
            case 3:
                return "退回";
            case 4:
                return "冲正";
            default:
                return String.valueOf(bizType);
        }
    }

    /**
     * 收付类型 → 中文
     *
     * @param type 1-收款 2-付款
     * @return 中文名
     */
    static String payTypeName(Integer type) {
        if (type == null) {
            return "";
        }
        switch (type) {
            case 1:
                return "收款";
            case 2:
                return "付款";
            default:
                return String.valueOf(type);
        }
    }

    /**
     * 金额格式化（空值 → 空串；非空 → 两位小数的纯数字串）
     *
     * 只在 Excel 单元格里用：金额列必须是**数字或可解析的字符串**，
     * 不能带千分位逗号（否则下游 Excel 会当成文本，用户没法再求和）。
     *
     * @param amount 金额
     * @return 字符串
     */
    public static String formatAmount(BigDecimal amount) {
        return amount == null ? StrUtil.EMPTY : amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

}
