package com.buildcloud.report.controller.admin.summary.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 管理后台 - 报表看板 Response VO（一次返回三类汇总 + 关键指标）
 *
 * ========== 为什么"看板"要在后端聚合而不是前端拼 ==========
 *
 * 1. **一次请求一个快照**：四个接口分别调用会在中间过程产生"总成本是 A 时刻、材料消耗是 B 时刻"
 *    的不一致视图，看板上数字互相对不上；
 * 2. **口径只有一份**：{@code costVsReceiptGap} 这类派生指标若放前端算，
 *    前后端各写一遍迟早漂移（且前端用浮点数算钱）；
 * 3. **省往返**：看板是首页，4 次 RTT 对弱网体验影响明显。
 *
 * {@link #metrics} 是"可扩展的扁平指标袋"：新增一个看板数字不需要改 VO 结构，
 * 也不需要前端发版（当前端按 key 读取时）。这是刻意的松耦合——但它**只放标量**，
 * 明细类数据都在 {@link #projectCost}/{@link #materialConsume}/{@link #payment} 里。
 *
 * @author buildcloud
 */
@Schema(description = "管理后台 - 报表看板 Response VO")
@Data
public class DashboardRespVO {

    @Schema(description = "项目成本汇总", requiredMode = Schema.RequiredMode.REQUIRED)
    private ProjectCostSummaryRespVO projectCost;

    @Schema(description = "材料消耗汇总", requiredMode = Schema.RequiredMode.REQUIRED)
    private MaterialConsumeSummaryRespVO materialConsume;

    @Schema(description = "收付款汇总", requiredMode = Schema.RequiredMode.REQUIRED)
    private PaymentSummaryRespVO payment;

    @Schema(description = "关键指标（扁平标量，key 见实现类）")
    private Map<String, Object> metrics;

    @Schema(description = "数据生成时间（前端据此显示 \"数据截至\"）")
    private LocalDateTime generatedAt;

}
