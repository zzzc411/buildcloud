package com.buildcloud.report.framework.rpc.config;

import cn.iocoder.yudao.module.infra.api.file.FileApi;
import cn.iocoder.yudao.module.system.api.notify.NotifyMessageSendApi;
import com.buildcloud.material.api.report.MaterialReportApi;
import com.buildcloud.project.api.report.ProjectReportApi;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Configuration;

/**
 * report 模块的 RPC 配置（plan-w6 Phase 3）
 *
 * ========== 这个类为什么必须存在（不是可选的样板） ==========
 *
 * 基座约定：`@EnableFeignClients` 必须**显式列出**要用的 Feign 客户端接口，
 * 否则该接口只是依赖包里的普通 interface，不会被注册成代理 Bean，注入时报
 * `A component required a bean of type '...' that could not be found`（lessons L2-15，
 * material 侧在 BpmProcessInstanceApi / NotifyMessageSendApi / ProjectCostApi 上各踩过一次）。
 *
 * 本模块一共 4 个外部契约，覆盖"数据从哪来 + 文件往哪去 + 完事通知谁"：
 *
 * | 客户端 | 提供方 | 用途 | 失败语义 |
 * | --- | --- | --- | --- |
 * | {@link ProjectReportApi} | buildcloud-project-server | 项目成本 / 收付款明细（游标分页） | 抛异常 → 任务可重试 |
 * | {@link MaterialReportApi} | buildcloud-material-server | 材料消耗明细（游标分页） | 抛异常 → 任务可重试 |
 * | {@link FileApi} | infra-server（基座） | 导出文件写入对象存储（MinIO），返回下载 URL | 抛异常 → 任务可重试 |
 * | {@link NotifyMessageSendApi} | system-server（基座） | 导出完成后发站内信 | **吞掉异常**，降级为日志 |
 *
 * 注意最后一行：通知是**旁路**，它的失败不能让"文件已生成"变成"任务失败"。
 * 这条不是风格选择，而是账务/审计口径——文件已经在对象存储里了，任务就该是 DONE，
 * 通知失败只说明"用户不知道文件好了"，人工补发即可（见 ReportJobNotifier 的降级表）。
 *
 * ========== bean 名显式取 reportRpcConfiguration ==========
 *
 * 与 projectRpcConfiguration / materialRpcConfiguration 区分，将来单体聚合部署时不会撞名
 * （`spring.main.allow-bean-definition-overriding: true` 会静默覆盖，那就不报错只行为变了）。
 *
 * @author buildcloud
 */
@Configuration(value = "reportRpcConfiguration", proxyBeanMethods = false)
@EnableFeignClients(clients = {ProjectReportApi.class, MaterialReportApi.class,
        FileApi.class, NotifyMessageSendApi.class})
public class RpcConfiguration {
}
