package com.buildcloud.material.api.report;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.material.api.report.dto.MaterialConsumeQueryCondDTO;
import com.buildcloud.material.api.report.dto.MaterialConsumeReportRowDTO;
import com.buildcloud.material.enums.ApiConstants;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.List;

/**
 * 材料消耗数据源 RPC 接口（material 侧提供，报表中心消费；plan-w6 Phase 3）
 *
 * ========== 为什么报表必须走这个接口，而不是直连 bc_stock_log ==========
 *
 * {@code bc_stock_log} 在 W6 是**分片表**（按 project_id 哈希 4 库 8 表，spec §6.3），
 * 它的库表拓扑是 material 域的私有实现细节：
 * <ul>
 *   <li>报表若直连，就等于把 32 个分片的物理地址写死到另一个服务里——分片扩容（4→8 库）时
 *       报表会静默查到错的数据（漏片），而且这种错不会报错；</li>
 *   <li>跨服务直连别人的库违反 AGENTS R-2 的分层精神：库是服务的内部状态，跨服务只认 RPC 契约。</li>
 * </ul>
 * 由 material 提供本接口后，分片路由、聚合下推、流量限制都在数据归属方内部完成，
 * 报表侧只看到"游标分页的明细行"。
 *
 * ========== 返回明细而不是返回 SUM（与 project 侧同一决策） ==========
 *
 * 理由见 {@code ProjectReportApi} 类注释的 A/B 对比：聚合口径统一放在报表域，
 * 数据源只负责"按游标吐出明细"。代价由三处对冲：
 * 游标分页（不深翻页）、limit 上限（不拉爆提供方）、只投影报表列。
 *
 * ========== 失败语义 ==========
 *
 * 返回 {@link CommonResult}（不是裸 {@code List}）：HTTP 200 + body {@code code != 0}
 * 是基座的标准失败形态，裸返回会让调用方把"服务端抛异常"当成"没有数据"，
 * 导出会生成一个**空文件并标记成功**——这是本 Phase 最想避免的一类静默缺陷（lessons L3-10 同源）。
 *
 * @author buildcloud
 */
@FeignClient(name = ApiConstants.NAME)
public interface MaterialReportApi {

    /**
     * 分批拉取材料消耗明细（bc_stock_log 中 biz_type ∈ {2 申领扣减, 4 冲正}）
     *
     * @param cond 过滤 + 游标条件（{@code lastCreateTime}/{@code lastId} 为 null 表示取第一页）
     * @return 统一响应；data 为按 (createTime, id) 升序的明细行，行数小于 limit 即表示已到末尾
     */
    @PostMapping(ApiConstants.PREFIX + "/report/material-consume/page")
    CommonResult<List<MaterialConsumeReportRowDTO>> getMaterialConsumePage(@RequestBody MaterialConsumeQueryCondDTO cond);

}
