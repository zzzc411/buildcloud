package com.buildcloud.material.framework.sharding;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.sharding.api.sharding.standard.PreciseShardingValue;
import org.apache.shardingsphere.sharding.api.sharding.standard.RangeShardingValue;
import org.apache.shardingsphere.sharding.api.sharding.standard.StandardShardingAlgorithm;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Properties;

/**
 * ShardingSphere 5 的**标准分片算法**（STANDARD）：库路由与表路由各一个实例
 *
 * ========== 一、它在链路里的位置 ==========
 * <pre>
 *   SQL 进来 → SQL 解析（拿到 WHERE project_id = ? 的值）→ 本算法决定物理库/表 → 改写 SQL → 执行
 * </pre>
 * 因此「SQL 里必须带 project_id 条件」不是靠调用方自觉，而是**这一个类**在最后关口兜底：
 * 没有分片键值（`shardingValue == null`）直接抛 {@link StockLogShardingException}。
 *
 * ========== 二、为什么分成两个实例（db 与 table）而不是一个算法返回 32 个名字 ==========
 * ShardingSphere 的 STANDARD 算法在**规则维度**上生效：`databaseStrategy` 的算法只允许返回
 * "逻辑库名"（pm_log_0..3），`tableStrategy` 的算法只允许返回"物理表名"（bc_stock_log_0..7）。
 * 一次返回 32 个组合名是 5.0 的 INLINE 写法（`$->{...}` 支持 `${db}_${tbl}`），
 * 而 5.5 的 STANDARD 算法签名（{@link StandardShardingAlgorithm}）按单层返回。
 * 所以拆两个实例，用 {@link Mode} 区分各自负责哪一段；两段算法共用
 * {@link StockLogShardingRule} 的纯函数，保证"库 + 表"合起来仍是 32 片取模。
 *
 * ========== 三、RangeShardingValue 的处理：**拒绝范围分片 = 扫描全 32 片？不，是按范围展开** ==========
 * `WHERE project_id BETWEEN 1 AND 100` 是**合法**的（确实能缩小到若干片）：
 * 但 32 片对一个 100 宽的区间来说几乎等于全扫，而且会让"带分片键"变成事实上的广播。
 * 本实现的取舍：
 *   - 精确值（`=` / `IN`）→ 精确路由，正常路径；
 *   - 范围（`BETWEEN` / `>` / `<`）→ **按范围展开**（库维度最多 4 个、表维度最多 8 个），
 *     与 ShardingSphere 内置 MOD 的行为一致；但会打 WARN 日志，提示"该查询会跨 N 片"。
 *     不抛异常：范围查询在"统计某区间项目"的运维场景里是正当需求，
 *     强行拒绝会把运维逼回直连库（绕过分片），反而更危险。
 *
 * ========== 四、SPI 说明 ==========
 * 5.5 起用户自定义算法**不需要**注册
 * `META-INF/services/org.apache.shardingsphere.sharding.spi.ShardingAlgorithm`：
 * 走 Java 规则配置（`new ShardingSphereRuleBuilder...` / 直接 `setShardingAlgorithmName` +
 * `setProps`）时，算法实例由调用方 `new` 出来，SPI 注册只会带来"两个实例"的歧义。
 * 本项目的实例全部由 {@link StockLogShardingDataSourceConfiguration} 手工构造并注入。
 *
 * @author buildcloud
 */
@Slf4j
@Getter
public class StockLogShardingAlgorithm implements StandardShardingAlgorithm<Comparable<?>> {

    /**
     * 算法负责的分片维度
     */
    public enum Mode {
        /** 库维度：project_id % 4 → pm_log_0..3 */
        DATABASE,
        /** 表维度：(project_id / 4) % 8 → bc_stock_log_0..7 */
        TABLE
    }

    /**
     * 本实例负责的维度（由配置类注入，构造后不可变）
     *
     * ========== 为什么 ShardingSphere 反射构造后还要从 props 里再认一次 ==========
     * ShardingSphere 5.5 用 `CLASS_BASED` 创建算法实例时走的是
     * `Class.forName(algorithmClassName).getConstructor().newInstance()`（**无参构造**），
     * 随后调用 {@link #init(Properties)} 把规则里的 props 塞进来。
     * 所以：① 必须保留一个无参构造（默认 DATABASE，仅用于反射）；
     *      ② 真正的维度必须从 props 的 `mode` 读取——否则表维度实例会拿到 DATABASE 的默认值，
     *         表现为"库路由对、表路由全落在 bc_stock_log_0"（W6-P2 探针实测过这个坑）。
     */
    private Mode mode;

    /**
     * 当前分片维度下的"候选名字"总数（库 4 / 表 8），用于范围展开时兜底
     */
    private int targetCount;

    /**
     * ShardingSphere 规则配置里的 props
     */
    private Properties props = new Properties();

    public StockLogShardingAlgorithm() {
        applyMode(Mode.DATABASE);
    }

    public StockLogShardingAlgorithm(Mode mode) {
        applyMode(mode);
    }

    private void applyMode(Mode newMode) {
        this.mode = newMode;
        this.targetCount = newMode == Mode.DATABASE
                ? StockLogShardingRule.DATABASE_COUNT
                : StockLogShardingRule.TABLE_COUNT_PER_DATABASE;
    }

    /**
     * 精确路由：`WHERE project_id = ?` 或 `IN (?, ?)`
     *
     * @param availableTargetNames 该维度下所有候选名字（pm_log_0..3 或 bc_stock_log_0..7）
     * @param shardingValue        分片值（**为 null 就是分片键缺失**，直接拒绝）
     * @return 命中的物理库名/表名（永远 1 个）
     */
    @Override
    public String doSharding(Collection<String> availableTargetNames, PreciseShardingValue<Comparable<?>> shardingValue) {
        Long projectId = toLong(requireShardingValue(shardingValue));
        String target = resolveTarget(projectId);
        if (!availableTargetNames.contains(target)) {
            // 配置漂移（actualDataNodes 少配了某片）时立刻炸，而不是"路由到不存在的库表"变成 SQL 语法错误
            throw new StockLogShardingException("分片目标不在可用节点内：" + target
                    + "（availableTargetNames=" + availableTargetNames + "，projectId=" + projectId + "）");
        }
        if (log.isDebugEnabled()) {
            log.debug("[sharding] project_id={} → {} 维度命中 {}", projectId, mode, target);
        }
        return target;
    }

    /**
     * 范围路由：`WHERE project_id BETWEEN ? AND ?` / `>` / `<`
     *
     * 见类注释第三节：按范围展开（库最多 4 个、表最多 8 个），并打 WARN 提示跨片数。
     *
     * @param availableTargetNames 该维度下所有候选名字
     * @param shardingValue        范围值（上下界为 null 表示无界）
     * @return 范围内命中的全部物理库名/表名
     */
    @Override
    public Collection<String> doSharding(Collection<String> availableTargetNames,
                                        RangeShardingValue<Comparable<?>> shardingValue) {
        if (shardingValue == null || shardingValue.getValueRange() == null) {
            throw new StockLogShardingException("bc_stock_log 的分片键 project_id 范围条件为空，拒绝路由");
        }
        var range = shardingValue.getValueRange();
        long lower = range.hasLowerBound() ? toLong(range.lowerEndpoint()) : Long.MIN_VALUE;
        long upper = range.hasUpperBound() ? toLong(range.upperEndpoint()) : Long.MAX_VALUE;
        // 库维度：project_id ∈ [lower, upper] 覆盖哪些 pm_log_{0..3}
        // 表维度：project_id / 4 ∈ [lower/4, upper/4] 覆盖哪些 bc_stock_log_{0..7}
        long lowerBucket = mode == Mode.DATABASE ? lower : Math.floorDiv(lower, StockLogShardingRule.DATABASE_COUNT);
        long upperBucket = mode == Mode.DATABASE ? upper : Math.floorDiv(upper, StockLogShardingRule.DATABASE_COUNT);
        Collection<String> targets = new ArrayList<>(targetCount);
        for (int index = 0; index < targetCount; index++) {
            // 区间是否与该分片的同余类相交：桶序号范围内存在 n 使 floorMod(n, targetCount) == index
            if (touchesBucket(lowerBucket, upperBucket, index)) {
                String name = mode == Mode.DATABASE
                        ? StockLogShardingRule.databaseName(index)
                        : StockLogShardingRule.tableName(index);
                if (availableTargetNames.contains(name)) {
                    targets.add(name);
                }
            }
        }
        if (targets.isEmpty()) {
            throw new StockLogShardingException("分片范围路由无命中：" + mode + " projectId ∈ [" + lower + ", " + upper + "]");
        }
        log.warn("[sharding] 范围分片条件 project_id ∈ [{}, {}] 命中 {} 个 {} 维度分片（{}）——"
                        + "范围查询会跨片，生产查询请改用 project_id 等值条件",
                lower, upper, targets.size(), mode, targets);
        return targets;
    }

    @Override
    public void init(Properties props) {
        this.props = props == null ? new Properties() : props;
        String modeName = this.props.getProperty("mode");
        if (modeName != null && !modeName.isBlank()) {
            try {
                applyMode(Mode.valueOf(modeName.trim().toUpperCase(java.util.Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw new StockLogShardingException("分片算法参数 mode 非法：" + modeName
                        + "（合法值 DATABASE / TABLE）", e);
            }
        }
    }

    @Override
    public String getType() {
        return "BC_STOCK_LOG_PROJECT_ID";
    }

    // ========== 内部方法 ==========

    private String resolveTarget(Long projectId) {
        return mode == Mode.DATABASE
                ? StockLogShardingRule.databaseName(StockLogShardingRule.databaseIndex(projectId))
                : StockLogShardingRule.tableName(StockLogShardingRule.tableIndex(projectId));
    }

    private Object requireShardingValue(PreciseShardingValue<Comparable<?>> shardingValue) {
        if (shardingValue == null || shardingValue.getValue() == null) {
            // 这就是 spec §6.3「必须带项目条件」的落地位置：**拒绝**而不是广播 32 片
            throw new StockLogShardingException("bc_stock_log 的分片键 project_id 缺失："
                    + "该表按 project_id 分 32 片（4 库 × 8 表），缺少 project_id 条件的 SQL 会广播到全部分片，"
                    + "已在分片算法层拒绝（spec §6.3：全局查询必须带项目条件，或走异步聚合）");
        }
        return shardingValue.getValue();
    }

    /**
     * 把分片值转成 long
     *
     * 正常链路里 projectId 是 Long；但 ShardingSphere 从 SQL 字面量解析时可能给出
     * `BigInteger`（MySQL 的 BIGINT 无符号大数）或字符串，统一按 longValue 处理。
     */
    private static Long toLong(Object value) {
        if (value == null) {
            throw new StockLogShardingException("bc_stock_log 的分片键 project_id 为空值");
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            throw new StockLogShardingException("bc_stock_log 的分片键 project_id 不是合法整数：" + value, e);
        }
    }

    /**
     * 区间 [lowerBucket, upperBucket] 内是否存在 n 使 floorMod(n, targetCount) == index
     *
     * 判定方式：区间长度 ≥ targetCount 必然全覆盖；否则把区间起点归约到 [0, targetCount) 后
     * 判断 index 是否落在"起点 → 起点 + 区间长度"的环形窗口内（用偏移量比较，避免环断裂）。
     */
    private boolean touchesBucket(long lowerBucket, long upperBucket, int index) {
        if (lowerBucket > upperBucket) {
            return false;
        }
        long span = upperBucket - lowerBucket;
        // 跨度溢出（Long.MAX_VALUE 上界）或跨度已覆盖 >= targetCount 个连续整数 → 全部同余类都命中
        if (span < 0 || span + 1 >= targetCount) {
            return true;
        }
        // 把区间起点归约到 [0, targetCount)，再算 index 相对起点的环形偏移：
        // 偏移在 [0, span] 之内即命中（环形窗口，天然处理"跨过 targetCount-1 回到 0"的断裂）
        int start = (int) Math.floorMod(lowerBucket, (long) targetCount);
        int offset = (int) Math.floorMod((long) index - start, (long) targetCount);
        return offset <= span;
    }

}
