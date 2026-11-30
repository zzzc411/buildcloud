package com.buildcloud.report.service.job;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.system.api.notify.NotifyMessageSendApi;
import cn.iocoder.yudao.module.system.api.notify.dto.NotifySendSingleToUserReqDTO;
import com.buildcloud.report.dal.dataobject.job.ReportJobDO;
import com.buildcloud.report.enums.ReportTypeEnum;
import com.buildcloud.report.framework.job.config.ReportJobProperties;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 导出完成通知（站内信；spec v1.2 §5.4「上传 MinIO → 站内信通知下载 → DONE」）
 *
 * ========== 降级方案（任务书要求：不可用则降级为日志 + 说明） ==========
 *
 * | 情形 | 行为 | 为什么 |
 * | --- | --- | --- |
 * | 任务没有发起人（requestUserId 为空/0，系统任务） | 不打站内信，只打 info 日志 | 没有收件人，凭空写死一个 id 会在某天变成"发给不存在/不相干的人" |
 * | 模板编码未配置（空） | 只打日志 | 配置缺失属于部署问题，不该让任务失败 |
 * | RPC 返回 {@code code != 0}（如模板不存在） | 记 warn 日志（含 code/msg） | 文件已经在对象存储里了，任务结论不该被通知影响 |
 * | RPC 抛异常（system-server 未启动 / 超时 / 网络不通） | **catch 住**，记 warn 日志 | 通知是**旁路**：它失败只说明"用户不知道文件好了"，人工补发即可（列表里能看到 DONE + 下载链接） |
 *
 * **绝不外抛**：若通知异常冒到执行器，会把"文件已生成"变成"任务失败"，
 * 用户重试一次就又多生成一份文件——拿产出换通知，是明确错误的取舍
 * （与 material 的 ReconcileAlertService 同一口径）。
 *
 * ========== 为什么文案只用"任务号 + 类型 + 行数 + 链接"，不放业务数据 ==========
 *
 * 站内信会长期留痕、可能被导出/转发。放业务明细（金额、项目名）等于把报表内容抄一份到消息表，
 * 既扩大数据暴露面，又会出现"消息里的数字与文件不一致"（两个时点）。只给**指针**，人点链接看文件。
 *
 * @author buildcloud
 */
@Service
@Slf4j
public class ReportJobNotifier {

    @Resource
    private NotifyMessageSendApi notifyMessageSendApi;

    @Resource
    private ReportJobProperties reportJobProperties;

    /**
     * 通知导出完成
     *
     * @param job     任务
     * @param fileUrl 文件下载地址
     * @param rows    总行数
     * @return 是否成功送出（便于单测断言；**调用方不应根据它改变任务结论**）
     */
    public boolean notifyDone(ReportJobDO job, String fileUrl, int rows) {
        ReportTypeEnum reportType = ReportTypeEnum.valueOf(job.getReportType());
        String typeName = reportType == null ? "报表" : reportType.getName();
        Long userId = job.getRequestUserId();
        if (userId == null || userId <= 0) {
            log.info("[notifyDone][任务无发起人，跳过站内信 jobNo={} type={} rows={} fileUrl={}]",
                    job.getJobNo(), typeName, rows, fileUrl);
            return false;
        }
        String templateCode = reportJobProperties.getNotifyTemplateCode();
        if (StrUtil.isBlank(templateCode)) {
            log.warn("[notifyDone][未配置通知模板编码（buildcloud.report.notify-template-code），已降级为日志 jobNo={}]",
                    job.getJobNo());
            return false;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("jobNo", job.getJobNo());
        params.put("reportType", typeName);
        params.put("totalRows", rows);
        params.put("fileUrl", StrUtil.nullToEmpty(fileUrl));
        try {
            NotifySendSingleToUserReqDTO reqDTO = new NotifySendSingleToUserReqDTO();
            reqDTO.setUserId(userId);
            reqDTO.setTemplateCode(templateCode);
            reqDTO.setTemplateParams(params);
            CommonResult<Long> result = notifyMessageSendApi.sendSingleMessageToAdmin(reqDTO);
            if (result == null || !CommonResult.isSuccess(result.getCode())) {
                log.warn("[notifyDone][站内信发送失败（已降级为日志）jobNo={} userId={} code={} msg={}]",
                        job.getJobNo(), userId, result == null ? null : result.getCode(),
                        result == null ? null : result.getMsg());
                return false;
            }
            log.info("[notifyDone][站内信已发送 jobNo={} userId={} messageId={} rows={}]",
                    job.getJobNo(), userId, result.getData(), rows);
            return true;
        } catch (Exception e) {
            // system-server 未启动 / 超时 / 网络不通：**绝不外抛**（理由见类注释降级表）
            log.warn("[notifyDone][站内信发送异常（已降级为日志）jobNo={} userId={} fileUrl={}]",
                    job.getJobNo(), userId, fileUrl, e);
            return false;
        }
    }

}
