package com.buildcloud.report.service.job;

import com.buildcloud.report.enums.ReportTypeEnum;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 导出任务号生成器（bc_report_job.job_no）
 *
 * ========== 格式 ==========
 *
 * <pre>
 *   {类型码}{yyyyMMddHHmmss}{6 位 Base32 随机}
 *   例：PC20261130213000A1B2C3
 * </pre>
 *
 * - 类型码：PC 项目成本 / MC 材料消耗 / PM 收付款（人一眼看出是哪类导出）；
 * - 时间：便于按时间排序与在日志里定位（不是业务逻辑依据，排序仍以主键为准）；
 * - 6 位随机：**防止任务号可枚举**。
 *
 * ========== 为什么必须带随机段（不是"好看"） ==========
 *
 * 任务号会出现在下载 URL 与站内信里，是**对外可见**的标识。如果它只是时间戳，
 * 任何人都能构造出别人的任务号去查详情/下载文件（当前接口有权限校验，但纵深防御要求
 * 标识本身不可猜）。6 位 Base32（32^6 ≈ 10 亿）配合单秒生成量，碰撞概率可忽略；
 * 即便碰撞，唯一索引 uk_job_no 会兜底报错而不是静默覆盖。
 *
 * ========== 为什么不用 UUID / 雪花 ID ==========
 *
 * UUID 36 字符且不可读（日志里没法快速对照"这是哪次导出"）；
 * 雪花 ID 不可读且与主键重复（id 已经是雪花/AUTO），没有额外信息量。
 * "可读 + 不可枚举"用上面的组合刚好同时满足，且长度可控（varchar(64) 足够）。
 *
 * 用 {@link SecureRandom} 而不是 {@link java.util.Random}：后者是可预测的线性同余序列，
 * 知道一个任务号就能推出后续任务号的随机段——那等于没有随机段。
 *
 * @author buildcloud
 */
public final class ReportJobNoGenerator {

    /**
     * Base32 字母表（去掉易混淆的 0/O/1/I，便于人读与口述）
     */
    private static final char[] ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();

    /**
     * 时间部分格式
     */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    /**
     * 随机段长度
     */
    private static final int RANDOM_LENGTH = 6;

    /**
     * 安全随机源（进程内共享；SecureRandom 本身线程安全）
     */
    private static final SecureRandom RANDOM = new SecureRandom();

    private ReportJobNoGenerator() {
    }

    /**
     * 生成任务号
     *
     * @param reportType 报表类型（决定类型码）
     * @return 任务号
     */
    public static String generate(ReportTypeEnum reportType) {
        return typeCode(reportType) + LocalDateTime.now().format(TIME_FORMAT) + randomSuffix();
    }

    /**
     * 报表类型 → 类型码
     *
     * @param reportType 报表类型
     * @return 两位类型码
     */
    static String typeCode(ReportTypeEnum reportType) {
        switch (reportType) {
            case PROJECT_COST:
                return "PC";
            case MATERIAL_CONSUME:
                return "MC";
            case PAYMENT:
                return "PM";
            default:
                // 理论不可达：枚举新增值时会编译期强制在这里加分支（switch 无 default 时 IDE 会提示）
                return "RC";
        }
    }

    /**
     * 生成随机段
     *
     * @return 6 位 Base32 随机串
     */
    static String randomSuffix() {
        StringBuilder builder = new StringBuilder(RANDOM_LENGTH);
        for (int i = 0; i < RANDOM_LENGTH; i++) {
            builder.append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]);
        }
        return builder.toString();
    }

}
