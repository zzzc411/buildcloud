package com.buildcloud.report.enums;

/**
 * 报表任务状态枚举（bc_report_job.status，spec v1.2 §5.4）
 *
 * ========== 状态机（严格单向，只能用 CAS SQL 迁移） ==========
 *
 * <pre>
 *   WAITING(0) ──抢占──► RUNNING(1) ──成功──► DONE(2)
 *       ▲                   │
 *       │                   └──失败（可重试）──► 回到 WAITING（retry_count + 1）
 *       │                   └──失败（不可重试 / 重试耗尽）──► FAILED(3)
 *       └──── 人工重试（FAILED → WAITING，可选） ────
 * </pre>
 *
 * **不允许**的迁移（每一条都有对应的单测钉住）：
 * <ul>
 *   <li>DONE → 任意：成功任务重跑会覆盖已下载过的文件，用户拿到的链接内容会变；</li>
 *   <li>RUNNING → RUNNING：并发的第二次抢占必须失败（否则两个执行器同时写同一个文件）；</li>
 *   <li>FAILED → DONE 直跳：失败任务必须先回到 WAITING 再被抢占，绕过 RUNNING 会跳过文件生成。</li>
 * </ul>
 *
 * ========== 为什么没有 CANCELED ==========
 *
 * 见 {@code sql/buildcloud/15-report-job.sql} 第 3 节：取消与执行并发时无法在"写文件中"安全打断，
 * 正确的取消要在分片边界检查标志位。本 Phase 不臆造该状态，需要时再加。
 *
 * @author buildcloud
 */
public enum ReportJobStatusEnum {

    /**
     * 待执行：已受理、等待调度器抢占
     */
    WAITING(0, "待执行"),

    /**
     * 执行中：已被某个执行器抢占（同一时刻只应有一个）
     */
    RUNNING(1, "执行中"),

    /**
     * 成功：文件已生成并上传，file_url 已回填
     */
    DONE(2, "成功"),

    /**
     * 失败：不可重试或重试耗尽，fail_reason 已回填
     */
    FAILED(3, "失败");

    /**
     * 数据库存储值
     */
    private final Integer status;

    /**
     * 中文名称
     */
    private final String name;

    ReportJobStatusEnum(Integer status, String name) {
        this.status = status;
        this.name = name;
    }

    public Integer getStatus() {
        return status;
    }

    public String getName() {
        return name;
    }

    /**
     * 按存储值反查枚举
     *
     * @param status 存储值
     * @return 枚举；未知值返回 null
     */
    public static ReportJobStatusEnum valueOf(Integer status) {
        if (status == null) {
            return null;
        }
        for (ReportJobStatusEnum item : values()) {
            if (item.status.equals(status)) {
                return item;
            }
        }
        return null;
    }

}
