package com.buildcloud.report.dal.dataobject.job;

import cn.iocoder.yudao.framework.tenant.core.db.TenantBaseDO;
import com.baomidou.mybatisplus.annotation.KeySequence;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * 报表异步导出任务 DO（spec v1.2 §5.4「bc_report_job」）
 *
 * 建表见 {@code sql/buildcloud/15-report-job.sql}（幂等；该文件头部对状态机、分片进度 JSON
 * 的选型有完整说明，改本类前先读它）。
 *
 * 继承 {@link TenantBaseDO}（AGENTS R-8）：表含 {@code tenant_id}，基座多租户插件只对
 * {@code TenantBaseDO} 的子类自动追加租户条件。本表的租户边界格外要紧——
 * 导出文件是可下载的整表数据，漏了租户条件就是跨租户数据泄漏。
 *
 * ========== 字段与"谁能改"（防止有人用 updateById 一把梭） ==========
 *
 * | 字段 | 写入方 | 注意 |
 * | --- | --- | --- |
 * | jobNo / reportType / queryParams / paramsHash / requestUserId | 建任务时一次写入 | 之后**永不修改**（修改等于换了任务） |
 * | status | 状态机 CAS SQL | 禁止 updateById，必须带原状态做条件（见 ReportJobMapper） |
 * | retryCount | 状态机（抢占失败回退 / 重试） | 与 status 同一条 SQL 更新，避免"状态改了次数没改" |
 * | fileUrl / totalRows / progress / shardIndex / shardTotal | 执行器推进 | 与 status 分开更新（执行中的进度不该被当作状态迁移） |
 *
 * @author buildcloud
 */
@TableName("bc_report_job")
@KeySequence("bc_report_job_seq") // 用于 Oracle、PostgreSQL、Kingbase、DB2、H2 数据库的主键自增；MySQL 走 AUTO_INCREMENT
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReportJobDO extends TenantBaseDO {

    /**
     * 任务编号（主键）
     */
    @TableId
    private Long id;

    /**
     * 任务号（对外可见的业务键，唯一）
     *
     * 由 `类型码 + yyyyMMddHHmmss + 6 位随机` 组成（见 ReportJobNoGenerator）：
     * 既便于人在日志里读，又**不可枚举**（随机段防止有人按序号猜测别人的任务）。
     */
    private String jobNo;

    /**
     * 报表类型：1-项目成本明细 2-材料消耗明细 3-收付款明细
     *
     * 枚举 {@link com.buildcloud.report.enums.ReportTypeEnum}
     */
    private Integer reportType;

    /**
     * 查询参数（JSON）
     *
     * 用 JSON 存而不是给每个维度建列：报表类型的过滤维度会随业务增长（本项目已有项目/时间/类型，
     * 后续可能有物料、合同方向…），每加一个维度就改表结构是不可接受的（改表要走 R-4 流程）。
     * 代价是**无法按参数维度做 SQL 过滤**——但业务上不存在"按查询参数查任务"的需求，
     * 需要时用 paramsHash 做等值匹配即可（见 {@link #paramsHash}）。
     */
    private String queryParams;

    /**
     * 状态：0-待执行 1-执行中 2-成功 3-失败
     *
     * 枚举 {@link com.buildcloud.report.enums.ReportJobStatusEnum}
     */
    private Integer status;

    /**
     * 导出文件下载地址（成功后才回填）
     *
     * 值来自基座 {@code FileApi#createFile} 返回的完整 URL（infra 的 file 配置决定是 MinIO 直链
     * 还是预签名地址）。**不在这里做 URL 拼接**：存储形态由 infra 决定，报表域不该知道 MinIO 的路径规则。
     */
    private String fileUrl;

    /**
     * 失败原因（成功时为空；超过 512 字符截断，完整栈在日志）
     */
    private String failReason;

    /**
     * 已导出行数（全部分片之和）
     */
    private Integer totalRows;

    /**
     * 已重试次数（每次被重新抢占执行 +1；达到阈值后不再自动重试）
     */
    private Integer retryCount;

    /**
     * 最后执行所在分片号（0 基；排障用，**不是**断点依据）
     */
    private Integer shardIndex;

    /**
     * 最后执行的分片总数（排障用，**不是**断点依据）
     */
    private Integer shardTotal;

    /**
     * 分片进度 JSON：{@code {"0":{"state":2,"rows":1000},"1":{"state":1,"rows":300}}}
     *
     * **断点续跑的唯一依据**（state：0-未开始 1-进行中 2-已完成）。用 JSON 而不是子表的理由见
     * 15-report-job.sql 第 4 节：分片总数是运行期决定的（= 执行器实例数），不可能建表时定型。
     */
    private String progress;

    /**
     * 查询参数 SHA-256（短期重复提交去重）
     *
     * 注意：**只做去重提示，不做唯一约束**——用户确实可能需要同一口径导两次（数据变了）。
     * 因此建任务时若发现"同人同类型同参数、且 60 秒内已有 WAITING/RUNNING 任务"，直接复用旧任务
     * （见 ReportJobServiceImpl#createJob 与 design-async-report.md「重复提交」）。
     */
    private String paramsHash;

    /**
     * 发起人用户编号（站内信通知对象；0 表示系统任务，不通知）
     */
    private Long requestUserId;

}
