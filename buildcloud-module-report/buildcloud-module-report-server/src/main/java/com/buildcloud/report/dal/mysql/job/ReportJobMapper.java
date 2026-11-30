package com.buildcloud.report.dal.mysql.job;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import com.buildcloud.report.controller.admin.job.vo.ReportJobPageReqVO;
import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.enums.ReportJobStatusEnum;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 报表导出任务 Mapper
 *
 * ========== 本类最重要的一条约定：状态迁移只能走 CAS SQL ==========
 *
 * 所有改 {@code status} 的方法都写成
 * {@code UPDATE ... SET status = #{new} WHERE id = ? AND status = #{old}}，
 * 靠**数据库行锁 + 影响行数**保证"同一时刻只有一个执行器能推进这个任务"。
 *
 * 为什么不能用 {@code updateById(DO)}：那是无条件更新，两个执行器同时抢占时后写的会覆盖先写的
 * （两个执行器都认为自己抢到了，于是各自写一份 Excel、各自上传、各自回填 file_url）。
 * 这种缺陷在单机测试里几乎不会出现，一上多副本必现，而且**不报错**——只是文件被覆盖了两次。
 * 这与 W5 的扣减 CAS 是同一类问题、同一类解法（lessons：CAS 的返回值必须断言影响行数）。
 *
 * ========== 为什么进度类字段（totalRows/progress）用独立方法更新 ==========
 *
 * 进度更新频率高（每个分片结束一次），且**不构成状态迁移**。若混进 CAS 状态语句，
 * 进度写失败会让状态迁移一起失败（反之亦然），两者失败的语义完全不同（前者只是数字没刷新，
 * 后者是任务卡死）。分开后：进度写失败只记 warn，状态写失败才抛异常。
 *
 * @author buildcloud
 */
@Mapper
public interface ReportJobMapper extends BaseMapperX<ReportJobDO> {

    /**
     * 按任务号查任务（对外接口的查询键）
     *
     * @param jobNo 任务号
     * @return 任务；不存在返回 null
     */
    default ReportJobDO selectByJobNo(String jobNo) {
        return selectOne(ReportJobDO::getJobNo, jobNo);
    }

    /**
     * 管理端分页（"我的导出"列表，按 id 倒序 = 最新在前）
     *
     * `requestUserId` 在 **SQL 层**过滤（不是内存过滤）：内存过滤会让 total 与实际返回条数对不上
     * （前端看到"共 100 条、每页 2 条"），而且深翻页时会把整页别人的数据都读出来白扫。
     * 传 null 表示不按用户过滤——**只允许内部调用**（管理端 Controller 永远传当前登录用户）。
     *
     * @param reqVO         分页 + 筛选条件
     * @param requestUserId 当前用户（null = 不过滤）
     * @return 分页结果
     */
    default PageResult<ReportJobDO> selectPage(ReportJobPageReqVO reqVO, Long requestUserId) {
        return selectPage(reqVO, new LambdaQueryWrapperX<ReportJobDO>()
                .eqIfPresent(ReportJobDO::getRequestUserId, requestUserId)
                .eqIfPresent(ReportJobDO::getReportType, reqVO.getReportType())
                .eqIfPresent(ReportJobDO::getStatus, reqVO.getStatus())
                .eqIfPresent(ReportJobDO::getJobNo, reqVO.getJobNo())
                .geIfPresent(ReportJobDO::getCreateTime, reqVO.getBeginTime())
                .leIfPresent(ReportJobDO::getCreateTime, reqVO.getEndTime())
                .orderByDesc(ReportJobDO::getId));
    }

    /**
     * 按状态捞任务（调度器的主查询；按 id 升序 = FIFO，避免大任务饥饿）
     *
     * @param status 状态
     * @param limit  最多返回条数
     * @return 任务列表
     */
    @Select("SELECT * FROM bc_report_job WHERE status = #{status} AND deleted = 0 "
            + "ORDER BY id ASC LIMIT #{limit}")
    List<ReportJobDO> selectListByStatus(@Param("status") Integer status, @Param("limit") int limit);

    /**
     * 抢占任务：CAS {@code WAITING → RUNNING}，并 retry_count + 1
     *
     * 一条 SQL 同时做两件事的理由：若分成"先 CAS 改状态、再 UPDATE 次数"，
     * 两次之间进程崩溃会留下"状态是 RUNNING 但次数没加"的任务，重试计数永远不准，
     * 最终表现为"失败任务被无限重试"。
     *
     * 为什么抢占即 +1（而不是"失败后才 +1"）：抢占是**不可回滚的确权动作**，
     * 执行器拿到它之后崩溃（进程被 kill）就再没有机会写"失败"了。
     * 在抢占这一瞬间记账，才能保证"执行器崩溃"这种最常见的重试场景也被计数覆盖。
     *
     * @param id 任务编号
     * @return 影响行数（1 = 抢占成功；0 = 已被别人抢走或状态已变）
     */
    @Update("UPDATE bc_report_job SET status = 1, retry_count = retry_count + 1, "
            + "updater = 'job', update_time = NOW() WHERE id = #{id} AND status = 0 AND deleted = 0")
    int casToRunning(@Param("id") Long id);

    /**
     * 置成功：CAS {@code RUNNING → DONE}，并回填文件地址与总行数
     *
     * @param id        任务编号
     * @param fileUrl   文件下载地址
     * @param totalRows 总行数
     * @return 影响行数
     */
    @Update("UPDATE bc_report_job SET status = 2, file_url = #{fileUrl}, total_rows = #{totalRows}, "
            + "fail_reason = NULL, updater = 'job', update_time = NOW() "
            + "WHERE id = #{id} AND status = 1 AND deleted = 0")
    int casToDone(@Param("id") Long id, @Param("fileUrl") String fileUrl, @Param("totalRows") int totalRows);

    /**
     * 置失败（终态）：CAS {@code RUNNING → FAILED}，并记录原因
     *
     * @param id         任务编号
     * @param failReason 失败原因（已截断）
     * @return 影响行数
     */
    @Update("UPDATE bc_report_job SET status = 3, fail_reason = #{failReason}, "
            + "updater = 'job', update_time = NOW() WHERE id = #{id} AND status = 1 AND deleted = 0")
    int casToFailed(@Param("id") Long id, @Param("failReason") String failReason);

    /**
     * 人工重试：CAS {@code FAILED(3) → WAITING(0)}，并**清空断点/行数/失败原因/执行次数**
     *
     * ========== 为什么必须是一条显式 SQL，而不是 updateById(DO) ==========
     *
     * MyBatis-Plus 的 {@code updateById} **忽略 null 字段**（默认 {@code FieldStrategy.NOT_NULL}），
     * 所以 {@code setProgress(null)} 不会生成 {@code SET progress = NULL}——人工重试后断点还在，
     * 下次执行会跳过"已完成"的分片，导出一个**新旧数据混杂**的文件。
     * 这个缺陷在本 Phase 的单测里被抓到（testRetryJob_failedToWaiting_clearsProgress），
     * 属于"看起来写了、其实没生效"的典型，故改成显式 SET 列表。
     *
     * 同时把 WHERE 带上 {@code status = 3}：并发下两个人都点"重试"时只有一个生效，
     * 不会出现"两次重试把重试次数归零两遍"的时序混乱。
     *
     * @param id 任务编号
     * @return 影响行数（1 = 重试成功；0 = 状态已不是 FAILED）
     */
    @Update("UPDATE bc_report_job SET status = 0, retry_count = 0, progress = NULL, total_rows = 0, "
            + "fail_reason = NULL, file_url = NULL, updater = 'retry', update_time = NOW() "
            + "WHERE id = #{id} AND status = 3 AND deleted = 0")
    int casRetryToWaiting(@Param("id") Long id);

    /**
     * 回退为待执行（可重试的失败）：CAS {@code RUNNING → WAITING}
     *
     * 为什么不直接置 FAILED 让下次重试：见 ReportJobServiceImpl#fail 的状态机说明——
     * 可重试错误回到 WAITING 才能被调度器再次捞到，且**保持"失败原因"**写进日志。
     *
     * @param id         任务编号
     * @param failReason 本次失败原因（保留在库上便于排障，成功时会被清空）
     * @return 影响行数
     */
    @Update("UPDATE bc_report_job SET status = 0, fail_reason = #{failReason}, "
            + "updater = 'job', update_time = NOW() WHERE id = #{id} AND status = 1 AND deleted = 0")
    int casBackToWaiting(@Param("id") Long id, @Param("failReason") String failReason);

    /**
     * 更新执行进度（**不参与状态机**，失败只记日志）
     *
     * @param id        任务编号
     * @param progress  分片进度 JSON
     * @param totalRows 已导出行数
     * @param shardIndex 本次分片号
     * @param shardTotal 本次分片总数
     * @return 影响行数
     */
    @Update("UPDATE bc_report_job SET progress = #{progress}, total_rows = #{totalRows}, "
            + "shard_index = #{shardIndex}, shard_total = #{shardTotal}, update_time = NOW() "
            + "WHERE id = #{id} AND deleted = 0")
    int updateProgress(@Param("id") Long id, @Param("progress") String progress, @Param("totalRows") int totalRows,
                       @Param("shardIndex") int shardIndex, @Param("shardTotal") int shardTotal);

    /**
     * 僵尸任务回收：把长时间停在 RUNNING 的任务置为 FAILED
     *
     * 为什么需要：执行器进程被 kill 时不会有任何机会写失败，任务会永久停在 RUNNING，
     * 调度器因为 CAS 抢占（只捞 WAITING）永远不会再碰它，最终"任务列表里一条永远转圈"。
     * 用 {@code update_time} 而不是 create_time 判断，因为执行中每次写进度都会刷新 update_time，
     * 所以"超时未刷新"才是真的没心跳。
     *
     * @param deadline 心跳截止时间（早于它的视为僵尸）
     * @param reason   置失败的原因
     * @param limit    单次最多回收条数（防止一次锁太多行）
     * @return 回收条数
     */
    @Update("UPDATE bc_report_job SET status = 3, fail_reason = #{reason}, updater = 'system', update_time = NOW() "
            + "WHERE status = 1 AND update_time < #{deadline} AND deleted = 0 LIMIT #{limit}")
    int recoverZombieJobs(@Param("deadline") java.time.LocalDateTime deadline, @Param("reason") String reason,
                          @Param("limit") int limit);

    /**
     * 统计指定状态的任务数（看板指标 / 告警阈值）
     *
     * @param status 状态
     * @return 条数
     */
    @Select("SELECT COUNT(1) FROM bc_report_job WHERE status = #{status} AND deleted = 0")
    long countByStatus(@Param("status") Integer status);

    /**
     * 查找"同人 + 同类型 + 同参数 + 指定状态"的最近一个任务（短窗口去重）
     *
     * @param requestUserId 发起人
     * @param reportType    报表类型
     * @param paramsHash    参数哈希
     * @param status        状态（通常是 WAITING）
     * @return 最近一个任务；不存在返回 null
     */
    @Select("SELECT * FROM bc_report_job WHERE request_user_id = #{requestUserId} "
            + "AND report_type = #{reportType} AND params_hash = #{paramsHash} "
            + "AND status = #{status} AND deleted = 0 ORDER BY id DESC LIMIT 1")
    ReportJobDO selectLatestByUserAndParams(@Param("requestUserId") Long requestUserId,
                                            @Param("reportType") Integer reportType,
                                            @Param("paramsHash") String paramsHash,
                                            @Param("status") Integer status);

    /**
     * 便捷方法：某状态的枚举入参版本（避免调用点到处 {@code .getStatus()}）
     *
     * @param status 状态枚举
     * @param limit  最多返回条数
     * @return 任务列表
     */
    default List<ReportJobDO> selectListByStatus(ReportJobStatusEnum status, int limit) {
        return selectListByStatus(status.getStatus(), limit);
    }

}
