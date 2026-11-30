package com.buildcloud.material.controller.admin.stock;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.buildcloud.material.framework.sharding.StockLogShardingRule;
import com.buildcloud.material.framework.sharding.StockLogShardingRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * 库存流水分片运维接口（spec §6.3：分片路由可观测）
 *
 * ========== 为什么需要它 ==========
 * 分片一旦生效，"某条流水落在哪一片"是排查/对账/迁移校验的第一问。这个接口把
 * {@link StockLogShardingRule} 的路由结果**暴露出来**（而不是让运维去记公式），并且顺带做一次
 * 真实的分片探测（该片是否存在、行数多少），避免"算法说在 1 号片、实际表没建"这类静默漂移。
 *
 * ========== 安全边界（R-9 / 权限） ==========
 * 路径首段 = 服务标识 `buildcloud-material`（AGENTS R-9，网关自动加 `/admin-api`）；
 * 需要权限 `material:stock:reconcile`（与对账手动触发接口同一权限位：都属于"运维看数据"的能力，
 * 不给普通业务角色）。**只读**：没有写/删接口，避免运维误操作改流水。
 *
 * @author buildcloud
 */
@Tag(name = "管理后台 - 库存流水分片")
@RestController
@RequestMapping("/buildcloud-material/stock/sharding")
public class StockLogShardingController {

    @Resource
    private StockLogShardingRepository stockLogShardingRepository;

    @Resource
    private JdbcTemplate jdbcTemplate;

    /**
     * 路由预览：给定 project_id，返回它落在哪个库/表/分片号
     *
     * @param projectId 项目编号（分片键）
     * @return 路由结果
     */
    @GetMapping("/route")
    @Operation(summary = "分片路由预览", description = "给定 project_id 返回物理库/表/分片号；同时探测该分片是否已建表及其当前行数")
    @Parameter(name = "projectId", description = "项目编号（分片键，必填）", required = true, example = "1")
    @PreAuthorize("@ss.hasPermission('material:stock:reconcile')")
    public CommonResult<Map<String, Object>> route(@RequestParam("projectId") Long projectId) {
        StockLogShardingRepository.RouteTarget target = stockLogShardingRepository.route(projectId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projectId", projectId);
        result.put("databaseName", target.databaseName());
        result.put("tableName", target.tableName());
        result.put("shardIndex", target.shardIndex());
        result.put("qualifiedTable", target.qualifiedTable());
        // 真实探测：该物理分片当前行数（表不存在时返回 exists=false，而不是 500——漂移要能看见）
        result.putAll(probeShard(target.databaseName(), target.tableName()));
        return success(result);
    }

    /**
     * 分片拓扑概览：4 库 × 8 表 = 32 片的建表情况与行数
     *
     * @return 每片的 schema/表名/是否存在/行数
     */
    @GetMapping("/topology")
    @Operation(summary = "分片拓扑概览", description = "返回 32 个物理分片的建表状态与行数，用于迁移前后分布核对")
    @PreAuthorize("@ss.hasPermission('material:stock:reconcile')")
    public CommonResult<Map<String, Object>> topology() {
        List<Map<String, Object>> shards = new ArrayList<>(StockLogShardingRule.TOTAL_SHARD_COUNT);
        long total = 0L;
        int existing = 0;
        for (int databaseIndex = 0; databaseIndex < StockLogShardingRule.DATABASE_COUNT; databaseIndex++) {
            for (int tableIndex = 0; tableIndex < StockLogShardingRule.TABLE_COUNT_PER_DATABASE; tableIndex++) {
                String schema = StockLogShardingRule.databaseName(databaseIndex);
                String table = StockLogShardingRule.tableName(tableIndex);
                Map<String, Object> probe = probeShard(schema, table);
                probe.put("databaseName", schema);
                probe.put("tableName", table);
                probe.put("shardIndex", databaseIndex + tableIndex * StockLogShardingRule.DATABASE_COUNT);
                shards.add(probe);
                if (Boolean.TRUE.equals(probe.get("exists"))) {
                    existing++;
                    total += ((Number) probe.get("rowCount")).longValue();
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("totalShards", StockLogShardingRule.TOTAL_SHARD_COUNT);
        result.put("existingShards", existing);
        result.put("totalRows", total);
        result.put("expectedShards", StockLogShardingRule.TOTAL_SHARD_COUNT);
        result.put("consistent", existing == StockLogShardingRule.TOTAL_SHARD_COUNT);
        result.put("shards", shards);
        return success(result);
    }

    /**
     * 探测单个物理分片
     *
     * @param schema 物理库名
     * @param table  物理表名
     * @return `{exists, rowCount, message?}`
     */
    private Map<String, Object> probeShard(String schema, String table) {
        Map<String, Object> probe = new LinkedHashMap<>();
        // 库名/表名来自 StockLogShardingRule 的白名单拼装，不是外部输入，故可直接拼接
        try {
            Long rowCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM `" + schema + "`.`" + table + "`", Long.class);
            probe.put("exists", true);
            probe.put("rowCount", rowCount == null ? 0L : rowCount);
        } catch (DataAccessException e) {
            // 表不存在 = 配置漂移，必须"能看见"而不是 500 掩盖：返回 exists=false + 原因
            probe.put("exists", false);
            probe.put("rowCount", 0L);
            probe.put("message", e.getMostSpecificCause().getMessage());
        }
        return probe;
    }

}
