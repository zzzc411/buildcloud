package com.buildcloud.report.service.job.bo;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 分片进度（bc_report_job.progress 的强类型视图；plan-w6 Phase 3「分片断点」）
 *
 * ========== 它要解决的问题（一句话） ==========
 *
 * 一次导出被切成 N 片并行跑，其中第 2 片失败了。重跑时**不能让已经成功的 1、3、4 片再导一遍**：
 * 那既浪费机器（可能是几十分钟的 IO），又会产生重复行（若分片写到同一个文件里）。
 * 因此每个分片完成后记一个"已完成"标记，重跑时跳过。
 *
 * ========== 状态的单向性（不能用"回退"实现重试） ==========
 *
 * <pre>
 *   PENDING(0) ──markRunning──► RUNNING(1) ──markDone──► DONE(2)
 *                                    └────markFailed────► 回到 PENDING（允许再次尝试）
 * </pre>
 *
 * 已 DONE 的分片**不允许**被改回 RUNNING/PENDING（{@link #markRunning} 会忽略），
 * 这是断点幂等的落地方式：重复调用 markDone 是幂等的（覆盖为同样状态），
 * 而误操作导致的回退会被静默拒绝——代价是"某分片数据变了想重导"要新建任务，这是刻意的。
 *
 * ========== 为什么用 JSON 字符串而不是子表 ==========
 *
 * 见 {@code sql/buildcloud/15-report-job.sql} 第 4 节。这里补充一条**实现层的**理由：
 * 进度更新必须是"读-改-写"整段 JSON，而这在单个任务的粒度上是安全的——
 * 同一任务同一时刻只应有一个执行器在推（CAS 抢占保证），且分片之间写的是不同的 key。
 * 若换成子表，反而要为"并发 INSERT 子行"引入唯一键与事务，收益为负。
 *
 * ========== 为什么这个类可以直接被单测覆盖 ==========
 *
 * 它是一个**纯对象**（无 Spring 依赖、无 DB、无时钟依赖），断点逻辑的全部语义都在
 * {@link #isCompleted}/{@link #markDone}/{@link #shouldSkip} 里。因此"重跑跳过已完成分片"
 * 这条验收标准能被最快的单测钉住，而不是靠起一个 XXL-Job 去跑（那种测试要么慢、要么跳过）。
 *
 * @author buildcloud
 */
@Slf4j
@Data
public class ReportJobProgress {

    /**
     * 分片状态：待执行
     */
    public static final int STATE_PENDING = 0;

    /**
     * 分片状态：进行中（执行器开始处理这一片；崩溃后可见"卡在进行中"）
     */
    public static final int STATE_RUNNING = 1;

    /**
     * 分片状态：已完成（**重跑时跳过**）
     */
    public static final int STATE_DONE = 2;

    /**
     * 每片进度：key = 分片号（字符串形式的整数，便于 JSON 序列化后直接给人看）
     */
    private Map<String, ShardState> shards = new LinkedHashMap<>();

    /**
     * 单个分片的进度
     */
    @Data
    public static class ShardState {

        /**
         * 分片状态（0/1/2）
         */
        private Integer state;

        /**
         * 该片已写入的行数
         */
        private Integer rows;

        /**
         * 该片处理的项目编号列表（排障用：重跑时能看出"这一片负责哪些项目"）
         *
         * 只保留数量与首尾更省空间，但这里选择保留完整列表：分片数很少（≤ 执行器副本数），
         * 项目数通常是几十个，JSON 也只有几百字节，换来的是"出事时能一眼看出漏了哪个项目"。
         */
        private java.util.List<Long> projectIds;

        public ShardState() {
        }

        public ShardState(Integer state, Integer rows) {
            this.state = state;
            this.rows = rows;
        }
    }

    /**
     * 从数据库列解析（null / 空 / 非法 JSON 一律返回空进度，**不抛异常**）
     *
     * 为什么不抛：progress 是**派生数据**，损坏的进度只应导致"这一轮多跑几片"，
     * 不应让整个导出任务失败。抛异常会让一次导出因为一个日志字段而永久卡死。
     *
     * @param json 库里的 progress 列
     * @return 进度对象（永不为 null）
     */
    public static ReportJobProgress parse(String json) {
        if (StrUtil.isBlank(json)) {
            return new ReportJobProgress();
        }
        try {
            ReportJobProgress progress = JsonUtils.parseObject(json, ReportJobProgress.class);
            if (progress == null) {
                return new ReportJobProgress();
            }
            if (progress.getShards() == null) {
                progress.setShards(new LinkedHashMap<>());
            }
            return progress;
        } catch (Exception e) {
            log.warn("[parse][分片进度 JSON 解析失败，按空进度处理 json={}]", json, e);
            return new ReportJobProgress();
        }
    }

    /**
     * 序列化为库列（空进度也返回合法 JSON `{}`，而不是 null）
     *
     * @return JSON 字符串
     */
    public String toJson() {
        return JsonUtils.toJsonString(this);
    }

    /**
     * 取某分片的进度（不存在时返回占位对象，不写入 map）
     *
     * @param shardIndex 分片号
     * @return 进度（非 null）
     */
    public ShardState getShard(int shardIndex) {
        ShardState state = shards.get(String.valueOf(shardIndex));
        return state == null ? new ShardState(STATE_PENDING, 0) : state;
    }

    /**
     * 该分片是否已完成（**断点跳过的判据**）
     *
     * @param shardIndex 分片号
     * @return true = 已完成，重跑时应跳过
     */
    public boolean isCompleted(int shardIndex) {
        ShardState state = shards.get(String.valueOf(shardIndex));
        return state != null && state.getState() != null && state.getState() == STATE_DONE;
    }

    /**
     * 该分片是否应跳过（= 已完成）
     *
     * 单独提供一个语义化名字，是为了让调用点读起来是业务语言：
     * {@code if (progress.shouldSkip(idx)) { continue; }}
     *
     * @param shardIndex 分片号
     * @return 是否跳过
     */
    public boolean shouldSkip(int shardIndex) {
        return isCompleted(shardIndex);
    }

    /**
     * 标记某分片开始执行（已 DONE 的分片**保持不变**，见类注释「状态的单向性」）
     *
     * @param shardIndex 分片号
     * @param projectIds 该片负责的项目编号
     * @return this（便于链式调用）
     */
    public ReportJobProgress markRunning(int shardIndex, java.util.List<Long> projectIds) {
        if (isCompleted(shardIndex)) {
            log.debug("[markRunning][分片 {} 已完成，拒绝回退为进行中]", shardIndex);
            return this;
        }
        ShardState state = new ShardState(STATE_RUNNING, 0);
        state.setProjectIds(projectIds);
        shards.put(String.valueOf(shardIndex), state);
        return this;
    }

    /**
     * 标记某分片完成（**幂等**：重复调用结果相同）
     *
     * @param shardIndex 分片号
     * @param rows       该片写入行数
     * @return this
     */
    public ReportJobProgress markDone(int shardIndex, int rows) {
        ShardState old = shards.get(String.valueOf(shardIndex));
        ShardState state = new ShardState(STATE_DONE, rows);
        if (old != null) {
            state.setProjectIds(old.getProjectIds());
        }
        shards.put(String.valueOf(shardIndex), state);
        return this;
    }

    /**
     * 标记某分片失败（回到待执行，允许下次重跑再试；已 DONE 的分片不受影响）
     *
     * @param shardIndex 分片号
     * @param rows       失败前已写入行数（保留它便于判断"失败发生在中途还是开头"）
     * @return this
     */
    public ReportJobProgress markFailed(int shardIndex, int rows) {
        if (isCompleted(shardIndex)) {
            // 已完成的分片不应该被"失败"覆盖：那会让重跑把已经成功的一片再导一遍
            log.warn("[markFailed][分片 {} 已完成，忽略失败标记]", shardIndex);
            return this;
        }
        ShardState old = shards.get(String.valueOf(shardIndex));
        ShardState state = new ShardState(STATE_PENDING, rows);
        if (old != null) {
            state.setProjectIds(old.getProjectIds());
        }
        shards.put(String.valueOf(shardIndex), state);
        return this;
    }

    /**
     * 已完成分片数（看板/日志用）
     *
     * @return 完成的分片数
     */
    public int completedCount() {
        int count = 0;
        for (ShardState state : shards.values()) {
            if (state.getState() != null && state.getState() == STATE_DONE) {
                count++;
            }
        }
        return count;
    }

    /**
     * 全部分片是否都已完成（含"分片数为 0"的情况由调用方判断）
     *
     * @param shardTotal 分片总数
     * @return true = 全部完成
     */
    public boolean allCompleted(int shardTotal) {
        for (int i = 0; i < shardTotal; i++) {
            if (!isCompleted(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 汇总所有已完成分片的行数
     *
     * @return 总行数
     */
    public int totalDoneRows() {
        int total = 0;
        for (ShardState state : shards.values()) {
            if (state.getState() != null && state.getState() == STATE_DONE && state.getRows() != null) {
                total += state.getRows();
            }
        }
        return total;
    }

}
