package com.buildcloud.material.controller.admin.stock;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.common.util.object.BeanUtils;
import com.alibaba.csp.sentinel.annotation.SentinelResource;
import com.buildcloud.material.controller.admin.stock.vo.StockInboundReqVO;
import com.buildcloud.material.controller.admin.stock.vo.StockLogPageReqVO;
import com.buildcloud.material.controller.admin.stock.vo.StockLogRespVO;
import com.buildcloud.material.controller.admin.stock.vo.StockPageReqVO;
import com.buildcloud.material.controller.admin.stock.vo.StockRespVO;
import com.buildcloud.material.dal.dataobject.material.MaterialDO;
import com.buildcloud.material.dal.dataobject.stock.MaterialStockDO;
import com.buildcloud.material.dal.dataobject.stock.StockLogDO;
import com.buildcloud.material.dal.mysql.material.MaterialMapper;
import com.buildcloud.material.dal.mysql.stock.MaterialStockMapper;
import com.buildcloud.material.framework.sentinel.MaterialBlockHandler;
import com.buildcloud.material.framework.sentinel.MaterialSentinelConfig;
import com.buildcloud.material.service.stock.StockService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.CollectionUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * 管理后台 - 项目库存（含库存流水查询）
 *
 * URL 段遵循 AGENTS R-9：首段 = 服务标识 {@code buildcloud-material}，第二段 = 域 {@code stock}；
 * 经框架 adminApi 前缀（`**.controller.admin.**` → `/admin-api`）对外暴露：
 * http://127.0.0.1:48085/admin-api/buildcloud-material/stock/**
 *
 * 与流水接口的关系：流水是本域的**从属资源**（一定挂在某项目某物料下），故放在同一 Controller 下
 * （`/stock-log/page`）而不是另起 `/buildcloud-material/stock-log` —— 避免出现「流水」在没有库存
 * 语境时被误调用的入口，也让权限标识统一收在 `material:stock:*`。
 *
 * 权限标识沿用 {@code material:stock:*}（与 material 域菜单 SQL 一一对应）。
 *
 * @author buildcloud
 */
@Tag(name = "管理后台 - 项目库存")
@RestController
@RequestMapping("/buildcloud-material/stock")
@Validated
public class StockController {

    @Resource
    private StockService stockService;

    /** 仅用于列表页回填物料名称/规格/单位，不参与任何写路径 */
    @Resource
    private MaterialMapper materialMapper;

    /** 仅用于列表页回填项目名称 */
    @Resource
    private MaterialStockMapper materialStockMapper;

    @PostMapping("/inbound")
    @Operation(summary = "材料入库", description = "同一事务内 upsert 库存（乐观锁重试）+ 写入库流水（biz_type=1）")
    @PreAuthorize("@ss.hasPermission('material:stock:inbound')")
    public CommonResult<StockLogRespVO> inbound(@Valid @RequestBody StockInboundReqVO reqVO) {
        StockLogDO stockLog = stockService.inbound(reqVO);
        return success(BeanUtils.toBean(stockLog, StockLogRespVO.class));
    }

    @GetMapping("/get")
    @Operation(summary = "获得项目库存")
    @Parameter(name = "id", description = "库存编号", required = true, example = "1024")
    @PreAuthorize("@ss.hasPermission('material:stock:query')")
    @SentinelResource(
            value = MaterialSentinelConfig.RESOURCE_STOCK_QUERY,
            blockHandler = "stockQueryBlockHandler",
            blockHandlerClass = MaterialBlockHandler.class)
    public CommonResult<StockRespVO> getStock(@RequestParam("id") Long id) {
        MaterialStockDO stock = stockService.getStock(id);
        return success(BeanUtils.toBean(stock, StockRespVO.class));
    }

    @GetMapping("/page")
    @Operation(summary = "获得项目库存分页", description = "按项目/物料筛选：只传 projectId 看项目库存台账，只传 materialId 看跨项目分布")
    @PreAuthorize("@ss.hasPermission('material:stock:query')")
    public CommonResult<PageResult<StockRespVO>> getStockPage(@Valid StockPageReqVO pageReqVO) {
        PageResult<MaterialStockDO> pageResult = stockService.getStockPage(pageReqVO);
        PageResult<StockRespVO> result = BeanUtils.toBean(pageResult, StockRespVO.class);
        fillDisplayFields(result.getList());
        return success(result);
    }

    /**
     * 填充列表展示字段（项目名、物料名/规格/单位）
     *
     * 库存表只存 project_id / material_id，页面上却要显示名称。
     * 这里用「收集 id → 各一次批量查 → 内存回填」的方式，避免逐行查询（N+1）。
     * 物料走本模块的 MaterialMapper；项目名走原生 SQL（见 MaterialStockMapper 的说明）。
     */
    private void fillDisplayFields(List<StockRespVO> list) {
        if (CollectionUtils.isEmpty(list)) {
            return;
        }
        // 1) 物料名称 / 规格 / 单位
        Set<Long> materialIds = list.stream().map(StockRespVO::getMaterialId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (!materialIds.isEmpty()) {
            Map<Long, MaterialDO> materialMap = materialMapper.selectList(MaterialDO::getId, materialIds)
                    .stream().collect(Collectors.toMap(MaterialDO::getId, m -> m, (a, b) -> a));
            list.forEach(vo -> {
                MaterialDO m = materialMap.get(vo.getMaterialId());
                if (m != null) {
                    vo.setMaterialName(m.getName());
                    vo.setMaterialSpec(m.getSpec());
                    vo.setUnit(m.getUnit());
                }
            });
        }
        // 2) 项目名称
        Set<Long> projectIds = list.stream().map(StockRespVO::getProjectId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (!projectIds.isEmpty()) {
            Map<Long, Map<String, Object>> projectMap = materialStockMapper.selectProjectNameMap(projectIds);
            list.forEach(vo -> {
                Map<String, Object> row = projectMap.get(vo.getProjectId());
                if (row != null && row.get("project_name") != null) {
                    vo.setProjectName(String.valueOf(row.get("project_name")));
                }
            });
        }
    }

    @GetMapping("/stock-log/page")
    @Operation(summary = "获得库存流水分页",
            description = "按 projectId + materialId + bizType + 时间范围筛选；createTime 倒序（最新在前）")
    @PreAuthorize("@ss.hasPermission('material:stock:query')")
    public CommonResult<PageResult<StockLogRespVO>> getStockLogPage(@Valid StockLogPageReqVO pageReqVO) {
        PageResult<StockLogDO> pageResult = stockService.getStockLogPage(pageReqVO);
        return success(BeanUtils.toBean(pageResult, StockLogRespVO.class));
    }

}
