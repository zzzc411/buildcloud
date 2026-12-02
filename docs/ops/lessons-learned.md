# 实战经验与踩坑记录（lessons-learned）

| 项 | 内容 |
| --- | --- |
| 用途 | 沉淀 W0-W8 开发过程中**真实踩到的坑**与验证过的做法，供后续 Phase、子智能体派发上下文包、面试复盘复用 |
| 版本 | v3.0（覆盖 W0-W8，2026-12-02；85 条） |
| 迭代方式 | **追加式**：每个 Phase 收尾时追加条目，不删旧条目（已失效的标记「已失效」并注明原因） |
| 定位 | 不是教程，是「本项目在这台机器、这套基座上，什么会真的坏」的证据清单 |

> 与 AGENTS.md 的分工：AGENTS 是**必须遵守的红线**（结果导向），本文是**为什么红线长这样**（过程证据）。派发 worker 时把对应条目贴进上下文包，比只说「注意兼容性」有效得多。

---

## 一、环境类（Windows / PowerShell / JDK / Docker）

### L1-1 PowerShell 调用 Maven：`-D` 参数必须加引号

**现象**：`mvn -DskipTests -Dmaven.test.skip=true package` 报
`Unknown lifecycle phase ".test.skip=true"` / `LifecyclePhaseNotFoundException`。

**原因**：PowerShell 把 `-Dmaven.test.skip=true` 拆成两个 token。

**修复（分两种调用姿势，别混用）**：
- **PowerShell 直接调用**：`mvn -B -ntp '-DskipTests' '-Dmaven.test.skip=true' package`（必须加引号）；
- **`cmd /c "..."` 包裹**：`cmd /c "mvn -B -ntp -DskipTests -Dmaven.test.skip=true package"`（**外层双引号已足够，内层再加单引号会被 cmd 原样传给 Maven，报 `Unknown lifecycle phase "'-DskipTests'"`**）。

**影响面**：所有构建脚本、worker 派发指令都要写明调用姿势。已写入 AGENTS §6.7。
（W3-P1 实证：两种姿势混用会互相抵消，是高频误踩点。）

### L1-1b PowerShell 不支持 `<` 输入重定向

**现象**：`docker exec ... mysql ... < file.sql` 报 `RedirectionNotSupported`。
**修复**：`docker cp file.sql bc-mysql:/tmp/x.sql` + `docker exec ... sh -c 'mysql ... < /tmp/x.sql'`（重定向放进容器内 shell）。
**影响面**：所有「导入 SQL 到容器」的操作。已用于 W2/W3 的建表与菜单导入。

### L1-1c 运行中的 jar 会阻塞 `install` 的 repackage

**现象**：`install` 在 `spring-boot:repackage` 阶段失败 `Unable to rename ...jar to ...jar.original`。
**原因**：另一个进程正持有该 jar 文件句柄（服务还在跑）。
**修复**：**先停自己的服务**再打包。**不要为了打包去 kill 别人的/生产进程**——先问。

> ⚠️ **本条曾被错误地建议为「临时加 `-Dspring-boot.repackage.skip=true`」——该做法有害，见 L1-1f。**
> **正解**：停服务 → 完整打包（不带 skip）→ 重启验证。

### L1-1f `-Dspring-boot.repackage.skip=true` 会静默损坏运行中的服务（比直接失败更危险）

**现象**：服务进程还活着、端口还监听，但**所有请求超时**；`logs/*.err.log` 出现 `NoClassDefFoundError: ch/qos/logback/classic/spi/ThrowableProxy`；**jar 从 ~150MB 变成 156KB**。
**根因**：`repackage.skip` 只跳过 `repackage` 阶段，**不跳 `jar:jar`**。`jar:jar` 会把 `target/classes` 打成 **thin jar** 并**覆盖同名文件**。运行中的 JVM 已加载的类还在内存里，但**懒加载的类**（如只在异常日志路径才用的 `ThrowableProxy`）之后去 classpath 找已经找不到——所以不是启动即崩，而是**跑了很久后某条冷路径才炸**。
**修复三步**：① 停自己的服务；② 不带 skip 重打 fat jar（确认 150MB 左右）；③ 重启并 `curl health` 验证。
**影响面**：所有「一边跑服务一边 install」的联调。**这条修正了 L1-1c 的旧表述**——skip 不是「安全地只编译」，是「静默把 fat jar 换成 thin jar」。

### L1-1g MyBatis 注解 SQL 传 null 时间参数必须声明 `jdbcType`

**现象**：`updateStatusCas(..., timeoutTime=null)` 报 `JdbcType OTHER` 无法绑定。
**修复**：`COALESCE(#{timeoutTime,jdbcType=TIMESTAMP}, timeout_time)`。
**影响面**：所有「注解 SQL + 可空参数」。H2 下必现，MySQL 下偶发。

### L1-1d PowerShell 5.1 的 `Invoke-RestMethod` 会把中文 body 转成 `?`

**现象**：`Invoke-RestMethod -Body '{"name":"滨江商务中心"}'` 落库变 `????????`（HEX `3F3F…`）。
**原因**：PS 5.1 默认按 ISO-8859-1 编码 body，中文字符被替换。
**修复**：显式 UTF-8 字节体——
```powershell
$bytes = [Text.Encoding]::UTF8.GetBytes($json)
Invoke-RestMethod -Uri $u -Method Post -Headers @{'tenant-id'='1';'Content-Type'='application/json; charset=utf-8'} -Body $bytes
```
或用 `curl.exe --data-binary "@file.json"`（文件以 UTF-8 无 BOM 保存）。
**判别**：**这是客户端问题，不是服务端编码缺陷**——同一数据用 curl 提交时 `HEX()` 正常。W3-P2/P3 联调均踩到。

### L1-1e 多子域模块的 `@MapperScan` 扫描根

**现象**：project 服务含 `com.buildcloud.project` 与 `com.buildcloud.contract` 两个顶层域，测试配置把 `yudao.info.base-package` 写成 `com.buildcloud.project` 时，**contract 的 Mapper 扫不到**（`No qualifying bean`）。
**坑**：不能只改 base-package —— 它同时被 `mybatis-plus.type-aliases-package: ${yudao.info.base-package}.dal.dataobject` 引用，改成 `com.buildcloud` 会让 type-aliases 指向不存在的包。
**正确修法（两处一起改）**：
```yaml
yudao.info.base-package: com.buildcloud
mybatis-plus.type-aliases-package: ${yudao.info.base-package}.project.dal.dataobject,${yudao.info.base-package}.contract.dal.dataobject
```
（与主 `application.yaml` 写法一致）。改完即可删掉测试侧的临时补扫类。
**教训**：并行 worker 各自加「测试专属绕过」时，收尾要统一回正解，否则技术债会固化。

### L1-2 本机无 JDK 17，PATH 默认是 JDK 21

**现象**：`java -version` 是 21，基座 master-jdk17 编译/运行异常或行为不符。

**修复**：显式 `$env:JAVA_HOME='D:\project\tools\jdk-17.0.21.1+2'`（Temurin 17.0.21.1 已落盘）。基线：**构建与运行基座都必须用 17**。

### L1-3 `.env` / `.ps1` 必须 UTF-8；`.ps1` 必须带 BOM

**现象 A**：`docker compose` 报 `invalid UTF-8 text`。原因：PowerShell 5.1 的 `Set-Content` 默认 ANSI。
**修复 A**：`[IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding($false)))`（无 BOM）。

**现象 B**：`.ps1` 里中文注释让 PS 5.1 报 `Unexpected token`。
**修复 B**：`.ps1` 存为 **UTF-8 with BOM**（与 `.env` 相反，务必区分）。

### L1-4 `Start-Process -RedirectStandardOutput` 在本机必失败

**现象**：`已添加项。字典中的关键字:"NO_PROXY"…:"no_proxy"`。
**原因**：Windows 环境变量存在 `NO_PROXY`/`no_proxy` 大小写重名，PS 5.1 的 Environment provider 崩溃。
**修复**：改用 `.NET ProcessStartInfo`（`CreateNoWindow` + `cmd /c chcp 65001` 重定向），行为等价。

### L1-5 `-Services a,b` 传参被绑成单个字符串

**现象**：脚本报「未知的 -Services 取值：system,infra」。
**原因**：`powershell -File script.ps1 -Services system,infra` 把 `system,infra` 作为**一个**字符串绑到 `[string[]]`。
**修复**：脚本内二次按 `[,; ]` 拆分。

### L1-6 Docker Desktop 会随空闲/过夜自动退出

**现象**：`failed to connect to the docker API at npipe://...`。
**修复**：任何依赖 Docker 的派发前置先 `docker info` 探测并拉起；worker 上下文包写明「先探测守护进程」。

### L1-7 中间件容器内存预算（16G 机器）

实测：mysql 508MB / nacos 900MB / rocketmq broker 762MB / namesrv 232MB / redis 8MB / seata 545MB / xxl-job 535MB / pg 24MB / minio 212MB。
**关键约束**：`yudao-spring-boot-starter-mq` 启动期即建 Producer，**缺 namesrv 直接启动失败**；`xxl-job/seata/postgres/minio` 在 local profile 下不需要，可停掉省约 1.5GB。4 个 Java 服务约 1.73GB。

---

## 二、基座（yudao-cloud master-jdk17）类

### L2-1 `.gitignore` 裸目录规则会误伤 Java 包名 —— **最隐蔽的坑**

**现象**：本地一切正常，`git clone` 到干净目录后 `yudao-module-system-server` 编译失败：
`找不到符号 DictDataPageReqVO`。

**原因**：`.gitignore` 第 40 行裸 `data/` 规则按**任意层级**匹配，把 Java 包目录
`controller/admin/dict/vo/data/` 整层忽略了——`DictData*VO` 四个类**从未入仓**。本地因文件还在磁盘上，一直看不出来。

**修复**：改为 `/data/`（锚定仓库根）。

**教训（已写入 AGENTS）**：**`git clone` 到全新目录编译必须作为「仓库完整性」标准动作**，每个里程碑做一次。本地工作区状态会系统性掩盖 `.gitignore` 误伤。

### L2-2 DO 必须继承 `TenantBaseDO`（不是 `BaseDO`）

**现象**：生成器产出的 DO `extends BaseDO`，多租户隔离失效（查得到别家租户数据）。
**原因**：基座多租户插件只对 `TenantBaseDO` 的子类自动拼 `tenant_id` 条件。
**决策**：只要表有 `tenant_id` 列，DO 就必须 `extends TenantBaseDO`。生成器不会替你判断，**精修时必检**。

### L2-3 Controller URL 段 = 服务/模块标识，与基座约定一致

**现象**：生成器产出 `@RequestMapping("/project/project")`，直连 48084 用 `/admin-api/project/project/page` 正常，但**经网关 404**。
**原因**：基座 `WebProperties.adminApi = new Api("/admin-api", "**.controller.admin.**")` 只加 `/admin-api` 前缀，模块名不进 URL；网关靠 `Path=/admin-api/<svc>/**` 区分服务。基座自身 Controller 都写成 `/system/dict-type`（首段=服务名）。
**修复**：自研 Controller 一律 `@RequestMapping("/buildcloud-<svc>/<domain>")`，如 `/buildcloud-project/project`。

### L2-4 `security` starter 里 `rpc` 是 optional，不传递

**现象**：新模块启动失败 `Parameter 0 of method globalExceptionHandler … ApiErrorLogCommonApi could not be found`。
**原因**：`yudao-spring-boot-starter-security` 的 rpc 依赖是 `<optional>true</optional>`，但 `YudaoApiLogRpcAutoConfiguration` 要用它注册 Feign 客户端。基座 4 个 server pom 都**显式声明** rpc。
**修复**：自研 server 模块显式引 `yudao-spring-boot-starter-rpc`。

### L2-5 健康探活不能用 `/actuator/health`

**现象**：脚本轮询 `/actuator/health` 一直超时。
**原因**：`yudao-spring-boot-starter-monitor` 里 `spring-boot-starter-actuator` 是 optional，不传递；基座 system/infra/gateway 的 jar 里没有 actuator（bpm 有是因为 Flowable 传递）。
**修复**：脚本改用 **TCP 端口探测**（不依赖服务端实现）。

### L2-6 健康接口要加 `yudao.tenant.ignore-urls`

**现象**：`/admin-api/buildcloud-*/health` 缺 `tenant-id` 头报 400；带上又因 `validTenant` 依赖 system-server 报 500。
**修复**：在 `yudao.tenant.ignore-urls` 加入健康路径，探活不依赖 system-server。

### L2-7 BPM 表 DDL 不在开源仓库里

**事实**：`sql/mysql/ruoyi-vue-pro.sql` 中 `bpm_*` 建表数 **0**；官方仅通过星球附件分发（`bpm-2025-10-04.sql.zip`，成员授权）。
**本项目做法**：用户本地 `D:\project\yudao\芋道（2025年三月份更新）` 有 `bpm-2025-03-15.sql.zip`，解压得 8 张表；与当前 DO 对比后**只缺 7 列**，用 `sql/mysql/bpm-alter-2026-11-25.sql` 补齐。
**授权注意**：该 SQL 文件头已注明「成员授权，勿对外分发」。**公开仓库嵌入前需评估**——若要彻底规避，改为按 DO + 单测 DDL 自行还原 8 张表（待办）。

### L2-8 Flowable 首启会建 45 张表

`ACT_*` 39 张 + `FLW_*` 6 张，由 `flowable.database-schema-update=true` 自动完成，**约 60 秒**，勿误判卡死。

### L2-9 基座默认 Nacos 命名空间 `dev` 在 Nacos 3.0.3 下不可用

**原因**：容器 `NACOS_AUTH_ENABLE=false` 但 `console.enabled/admin.enabled=true` 且无初始用户 → 控制台与 v3 API 全 403，v1/v2 已移除（410），无法建 `dev`。
**处置**：local 配置用 `public`（ADR-002，临时）。

### L2-10 中文落库必须带 `--default-character-set=utf8mb4`

**现象**：`项目主表` 变 `é¡¹ç®ä¸»è¡¨`，**写入后不可修复只能重导**。
**验证法**：`SELECT HEX(name)` 应为 `E9A1B9E79BAEE4B8BBE8A1A8`（正常中文 GBK/UTF8 形态可辨）。

### L2-11 单模块 `package` 前要先 `install` 对应 `-api`

**现象**：`-pl <server> package` 报 `Could not resolve com.buildcloud:<module>-api`。
**修复**：`install -pl <api>,<server>`，或 `-am`（但 `-am` 会把整条依赖链重编，慢）。

### L2-12 BPM 跨服务审批回调：基座**对每条业务流程都要一个转发器**（W3-P4 实证）

**现象**：项目立项审批流程能正常发起（`ACT_HI_PROCINST` 有实例、`ACT_RU_TASK` 有「部门经理审批」待办），
bpm 的 `/admin-api/bpm/task/approve` 也返回成功、流程正常结束，但业务表 `bc_project.approval_status`
**停在 1（审批中）永不变化**，`buildcloud-project-server` 日志里连一条回调请求都没有。

**原因**：审批结果的回流是 `Flowable 事件 → BpmProcessInstanceEventListener → Spring ApplicationEvent`，
`ApplicationEvent` **只在发布它的 JVM 内传播**。跨服务必须由 bpm-server 那个 JVM 里再有一个监听器
HTTP 转发过去。基座 `yudao-module-bpm-server/.../api/event/` 下有 16 个这样的转发器，但
**是「每个流程 key 一个类」的硬编码结构**，没有通用配置化转发（无「按 key 查 URL 表」实现）。
所以基座没为你的流程 key 写过转发器时，链路就是断的——**而且断得很安静**：全程无报错，
只有业务状态不动。

**判别法（3 秒定位）**：审批完看业务表状态没变 → 去 bpm-server 日志搜
`sendHttpRequest` / `PROCESS_INSTANCE_HTTP_CALL_ERROR`：
- 有 `sendHttpRequest` 且 URL 是你的业务服务 → 转发器在，问题在接收端；
- **完全没有 `sendHttpRequest`** → 转发器不存在，就是本条（W3-P4 实测就是这种）。

**修复**：照抄基座同类（如 `OaLeaveApplyStatusListener`）新增一个转发类
（`getProcessDefinitionKey()` 返回你的流程 key + `BpmHttpRequestUtils.executeBpmHttpRequest(event, url, restTemplate)`），
并在 `framework/rpc/config/RpcConfiguration` 用 `@Bean @ConditionalOnMissingBean` 追加注册。
业务侧按双模式实现接收端（`extends BpmProcessInstanceStatusEventListener` 且同时 `@RestController`）。
**改基座记 ADR**（本项目 = ADR-003）。W4/W5 的 `payment-approve`/`requisition-approve` 各自还要再加一处。

### L2-13 BPMN 部署 500：单出线排他网关**不允许带条件表达式**（W3-P4 实证）

**现象**：`POST /admin-api/bpm/model/deploy` 返回 `code=500 msg=系统异常`，日志根因：
```
org.flowable.common.engine.api.FlowableException: Errors while parsing:
[Validation set: 'flowable-executable-process'
 | Problem: 'flowable-exclusive-gateway-condition-not-allowed-on-single-seq-flow']
: Exclusive gateway has only one outgoing sequence flow. This is not allowed to have a condition.
```
**原因**：BPMN 里写成了 `userTask → exclusiveGateway → 单条带 CDATA[${true}] 的 sequenceFlow → endEvent`。
为了「避免多出线无条件分支报错」而给单出线加 `${true}` 条件，反而触发另一条校验规则。
**修复**：**审批通过/驳回不需要网关**——通过由 `approveTask` 的 `taskService.complete` 正常流出，
驳回由 `rejectTask` 的 `moveTaskToEnd` 直接把任务搬到 `EndEvent`（`BpmnModelUtils#getEndEvent` 取
流程里第一个 EndEvent）。**去掉网关、userTask 直连单个 endEvent** 最简，也保证 `moveTaskToEnd`
取到的结束事件唯一。只有真正需要「按变量走不同分支」时才用排他网关，且那时必须是**多出线**。

### L2-14 部署脚本「复用已有模型」时必须刷新 bpmnXml（W3-P4 实证）

**现象**：改了 `sql/buildcloud/bpm/project-approve.bpmn20.xml` 再跑部署脚本，deploy 报的**还是改之前的错**，
像是文件没生效。
**原因**：`POST /admin-api/bpm/model/create` 在 key 已存在时返回 `1009002000 MODEL_KEY_EXISTS`，
脚本走「复用已有模型」分支拿 `modelId` 后直接 `deploy`——但**复用的模型里存的是当初创建时的旧 bpmnXml**，
`deploy` 部署的是模型内容，不是磁盘文件。
**修复**：复用分支必须显式把最新 XML 写回模型，再 deploy：
`PUT /admin-api/bpm/model/update-bpmn`，body `{ id, bpmnXml }`（该接口标了 `@Deprecated` 但仍可用；
若将来移除，改走 `PUT /admin-api/bpm/model/update` 带完整 metaInfo）。
**影响面**：所有「BPMN 作为仓库内源文件、用脚本部署」的项目；`scripts/bpm-deploy-project-approve.ps1` 已修。

### L2-15 引了 `yudao-module-bpm-api` 依赖 ≠ Feign 客户端可用：还必须 `@EnableFeignClients(clients=...)`（W4-P5 实证）

**现象**：material 服务加上 `yudao-module-bpm-api` 依赖后编译通过，但启动即失败：
```
APPLICATION FAILED TO START
A component required a bean of type 'cn.iocoder.yudao.module.bpm.api.task.BpmProcessInstanceApi'
that could not be found.
```
**原因**：`BpmProcessInstanceApi` 上只有 `@FeignClient`，**依赖包里的接口不会自动被注册成代理 Bean**。
必须由使用方显式声明 `@EnableFeignClients(clients = {BpmProcessInstanceApi.class})`（基座 oa-server 与
本项目 project-server 都是这么做的，各自有一个 `framework/rpc/config/RpcConfiguration`）。
`@SpringBootApplication` 默认只扫 `com.buildcloud.material` 包，扫不到基座包下的 Feign 接口。
**修复**：在业务模块内新增
```java
@Configuration(value = "materialRpcConfiguration", proxyBeanMethods = false)
@EnableFeignClients(clients = {BpmProcessInstanceApi.class})
public class RpcConfiguration {}
```
bean 名带模块前缀，避免将来聚合部署时与 project 模块的同名配置类冲突。
**判别**：启动日志里是 `required a bean of type ... could not be found` 且**只缺 Feign 接口**（不是缺 Mapper/DataSource）
→ 先查 `@EnableFeignClients`，不要去查依赖坐标。
**影响面**：任何「新增自研服务 + 要调基座 RPC」的场景（W5 的 report/ai 服务同样会遇到）。
**另一面**：本类改动只加了一行 import，不改变任何既有行为。

### L2-16 会签的「多次回调」在业务侧只表现为一次：中途状态要靠 `ACT_RU_TASK` 而非业务回调验证（W4-P5 实证）

**背景**：基座 `BpmParallelMultiInstanceBehavior` 把会签节点改写为并行多实例，
**实例结束事件只在 `nrOfCompletedInstances >= nrOfInstances` 时发布**。
因此「会签 2 人只批了 1 个」在业务侧**根本没有回调**——不是回调丢了，是流程还合法地在跑。
**踩坑姿势**：把「驳回后状态没变」误判为链路断开（L2-12 那条的误报）。
**正确验证口径（三项一起看）**：
1. `SELECT COUNT(*) FROM ACT_RU_TASK WHERE PROC_INST_ID_=?` —— 2 人会签应当是 2，批一个减一个；
2. `SELECT ASSIGNEE_ FROM ACT_RU_TASK` —— 两个任务应当是**两个不同的人**（验证 `${approvers}` 表达式取人生效）；
3. 业务表 `bc_requisition.status / approval_status` —— 只在任务数归零后才允许变化。
**实测（W4-P5 联调）**：approvers=[1,100] → `ACT_RU_TASK` 2 行，assignee 分别为 `1` 与 `100`；
admin(1) 批准后剩 1 行（assignee=100）、业务状态仍是 1；用 yudao(100) 登录再批准 → 任务归零、
bpm 转发器回调 `status=2`、业务状态 1→2、**库存未变**。
**附加坑**：基座 `/admin-api/bpm/task/approve` 是 **`PUT`** 而非 POST（用 POST 会得到
`code=405 请求方法不正确`，看着像接口不存在）；且**不能代替别人审批**——
用 admin 去批 assignee=100 的任务会返回 `1009005001 该任务的审批人不是你`。

### L2-17 PowerShell `Set-Content -Encoding utf8` 会给文件加 BOM，把 Java 源码编译炸掉（W4-P5 实证）

**现象**：对刚生成的 `.java` 做一次 `(Get-Content x -Raw) -replace ... | Set-Content -NoNewline -Encoding utf8 x`
之后编译报 `非法字符: '\ufeff'` + 后续几十条「需要 ')';」「非法类型开始」，错误行号指向中文字符串内部。
**双重根因**：
1. PS 5.1 的 `-Encoding utf8` 写入 **UTF-8 with BOM**，Java 编译器把 BOM 当非法字符；
2. 更隐蔽的是**读写往返的编码漂移**：`Get-Content -Raw` 按当前 ANSI 代码页读、再按 UTF-8 写回，
   中文注释被二次编码（`申请单编号` → `鐢抽鍗曠紪鍙`），从此**任何编译都不可能过**。
**修复**：改 Java 源文件一律用
`[IO.File]::ReadAllText($p, [Text.Encoding]::UTF8)` + `[IO.File]::WriteAllText($p, $text, (New-Object System.Text.UTF8Encoding($false)))`，
且**优先用编辑工具而不是 shell**；改完抽查首三字节应为 `112,97,99`（`pac`，即 `package`），
**绝不能是 `239,187,191`**（UTF-8 BOM）。
**与 L1-3 的关系**：`.ps1` 需要 BOM、`.env` 需要无 BOM、**`.java`/`.sql` 必须无 BOM**——三者相反，容易混。

---

## 三、流程与协作类

### L3-1 并行 worker 一律不执行 git 写操作

共享工作区下并发 git 操作互相锁 `.git/index.lock`。规则：**worker 只改文件，主控统一提交**。已写入 `_dispatch.md` §6。

### L3-2 「运行时自动重跑」会造出重复 worker

**现象**：已完成的 worker 被重新拉起，可能与新 Phase worker 同时跑。
**处置**：发现后立刻 `send_message` 停止指令；**同一时间只允许一个阶段 worker**。

### L3-3 worker 报告必须独立复核，不轻信

复核清单（主控固定动作）：
1. `git status` 范围 ⊆ 声明 writeScope（超出要追问理由，如 L2-1 属合理超范围）；
2. 独立跑一次编译与单测（worker 说成功可能是缓存）；
3. 独立跑 `scripts/scan-secrets.ps1`；
4. 抽查关键产出（如 Controller 路径、DO 基类）；
5. 看 diff 是否动了基座（R-2）。

### L3-4 「验收标准」要写成可执行的命令

反例：「管理端可登录」。正例：「`POST /auth/login` 返回 `code=0` 且 `menus=28`」。
W1-P2 正是因为验收写成命令，才能发现 `code=404/401` 是 HTTP 200 + JSON body（基座统一契约），避免误判失败。

### L3-5 派发上下文包要带「环境事实」与「已知坑」

有效上下文包结构（见 `_dispatch.md` §3）：身份约束 → 任务定位 → 必读清单（spec **章节号** 而非全文）→ 环境事实（JDK 路径、端口、内存约束）→ 交付物 → 验收标准 → 完成动作。
W2-P2/P4 worker 能自主发现 3 个脚本缺陷，部分得益于上下文里给了「本机 PS 5.1」这类事实。

### L3-6 文档版本纪律的实践收益

W1 读码发现 spec 两处与基座现状不符 → 升 v1.2（D23）而不是偷偷改代码；W2 裁剪后 `.gitignore` 缺陷 → 单独 `fix:` 提交而非混进 `feat:`。
**价值**：面试讲「我怎么处理需求与现实冲突」时，有 ADR 与变更记录作为证据链。

### L3-7 逻辑删除 + 唯一索引 = 500 灾难（W4-P2 实证，全仓口径）

**现象**：删除材料目录 `STEEL` 后重建同编码 → `{"code":500,"msg":"系统异常"}`，用户无法自助。
**根因链**：① 逻辑删除（`deleted=1`）；② **MySQL 唯一索引不感知 `deleted`**，已删行仍占位；③ Service 的 `selectByCode` 被逻辑删除插件过滤看不到已删行 → 校验通过 → INSERT 撞索引 → 500。
**关键实证**：基座 `system_users`/`system_role`/`system_dict_type` **只有 PRIMARY，没有任何业务唯一索引**——基座唯一性 100% 靠 Service 层。**这个坑是我们「比基座更严」引入的。**
**处置**：见 **ADR-004** 混合口径——A 类（编码/单号，人可重建）用 Service 校验**查已删行** + 可读报错；B 类（结构唯一，如 `stock(project,material)`）保留索引作**并发防线**（高并发热点表必须有硬约束）。
**A 类探测 SQL 必须绕过逻辑删除插件**：
```java
@Select("SELECT COUNT(*) FROM bc_xxx WHERE code = #{code}")  // 原生 SQL 能看到已删行
Long countByCodeIncludeDeleted(@Param("code") String code);
```
**影响面**：`bc_project.uk_project_no`、`bc_contract.uk_contract_no`、`bc_material*.uk_*`、`bc_supplier.uk_supplier_no`、`bc_requisition.uk_req_no`。W4 收尾需出 `08-unique-index-realign.sql` 统一口径。

### L3-8 空的 `.sql` 脚本会让 Spring 直接炸

**现象**：H2 单测 50 个全 ERROR，`IllegalArgumentException: 'script' must not be null or empty`。
**原因**：`ScriptUtils.splitSqlScript` 去掉注释后内容为空即抛错——**注释不算内容**。
**修复**：`create_tables.sql`/`clean.sql` 即使「本模块不建业务表」，也必须留一条无副作用的 `SELECT 1;`。

### L3-9 并行 worker 会互相停掉对方起的服务

**现象**：W4-P3 联调时发现 48080/48081/48082/48083 被另一 worker 停掉（对方要打包，怕 jar 占用）。
**处置**：并行派发时，**在上下文包里明确「不要杀别人的服务进程；端口已监听就复用」**；或给 worker 指定不同端口段。
**根因**：L1-1c（运行中 jar 阻塞 repackage）的正确解法是「停自己的服务」而非「杀所有 java 进程」。

### L3-10 「先查库再断言」会漏掉响应体缺陷（本阶段最有价值的一条）

**现象**：`cancel` 接口响应体返回 `approvalStatus: -1`，而库里是 `4`。单测原本 30 个全绿——因为断言写的是 `mapper.selectById(id)`（**重查库，天然正确值**）。
**根因**：状态推进走 CAS SQL 直接改库，Service 内存 DO 只回填了 `status`，忘了 `approvalStatus`；`timeoutTime` 两处各调 `LocalDateTime.now()` 导致值不一致。
**修复**：逐字段回填 + 时间只算一次复用；补 2 个**只断言 Service 返回值**的回归用例。
**通用教训**：**验收必须至少有一条「断言 Service 返回值 == 库值」**，否则「库里对、响应体错」整类缺陷完全不可见。
**影响面**：所有走 CAS / 手写 SQL 改状态的 Service（W3 的审批回调、W5 的扣减都有此风险）。

### L3-11 时间字段跨库往返会掉精度，断言必须用容差

**现象**：`assertEquals(库值, 返回值)` 差 200 纳秒失败（`...358167` vs `...358167200`）。
**根因**：Java `LocalDateTime` 纳秒精度 vs MySQL `datetime` 秒精度 / H2 `timestamp` 微秒精度。
**修复**：`Duration.between(a, b).abs().toMillis() < 1` 之类容差比，不用 `assertEquals`。
**影响面**：所有时间字段的断言。

### L3-12 降级数据库唯一约束后，业务层那层「兜底拦截」必须同步撤掉（W4-P6 实证）

**现象**：ADR-004 授权把 A 类唯一索引降级为普通索引（`sql/buildcloud/09-unique-index-realign.sql`），
改完索引后「删掉 STEEL 再建 STEEL」**依然失败**——因为 W4-P2 为绕开 500 而加的
`selectDeletedCount* > 0 → throw invalidParamException` 守卫还在，它把 ADR-004 要放行的动作又挡了回去。

**根因**：两层防线是**成对**的。W4-P2 的时序是「索引是真防线（会撞 1062）→ 业务层提前拦下给可读提示」；
ADR-004 拆掉第一层后，第二层就从「友好提示」变成「**虚假的唯一性约束**」——
用户看到的文案（"仍占用唯一索引，请更换编码"）描述的现象已经不存在了。

**修复**：降级索引的同一次提交里，删掉业务侧的「已删行探测」守卫，只保留「活跃行重名」校验；
`selectDeletedCount*` 保留但改作审计/回归查询（用途写进 Javadoc，否则下一个人又会把它接回校验链）。

**判别法**：改完索引后跑一遍**端到端业务动作**（不是查索引定义），`INSERT` 同码成功才算真降级；
单测要断言「库里 1 活跃 + 1 已删并存」。

**影响面**：任何「DB 约束 + Service 校验」双层的唯一性设计；W5-W7 新增表按 ADR-004 判 A/B 类时同样适用。

### L3-13 验证「索引口径变化」的因果关系，要在一次性探针库做前后对比（W4-P6 实证）

**现象**：主库上「删后重建成功」只能证明**现在能用**，证明不了「是这个索引造成的」；
而要证明就得把主库索引回退成唯一，等于把生产口径改回去（R-4）。

**做法**：`DROP DATABASE IF EXISTS bc_p6_probe; CREATE DATABASE bc_p6_probe;` 复制目标表 DDL，
在同一份数据上跑两遍同一个动作：
- before（唯一索引）：`ERROR 1062 Duplicate entry '1-XXX' for key 'bc_material_category.uk_material_category_code'`；
- after（09 脚本的 DDL）：INSERT 成功，库中 1 活跃 + 1 已删。
唯一变量是索引口径，因果成立。探针库用完可随时 DROP，不污染主库。

**两个 SQL 小坑**（做探针脚本时踩到）：
1. `SET @@error_count = 0` 不合法——`@@error_count` 是**只读**会话变量，重置只能靠 `SHOW WARNINGS` 顺带完成；
   脚本要自己维护计数（handler 里写用户变量）。
2. 裸 `INSERT` 撞 1062 会让 `mysql < file` **当场中断**（exit=1），后面的断言全跑不到；
   把待测语句包进带 `CONTINUE HANDLER FOR 1062` 的存储函数并返回 0/1，脚本才能一路跑到底。
   （另：`CREATE FUNCTION` 在开启 binlog 的 MySQL 8 上需要 `log_bin_trust_function_creators=1`。）

**影响面**：所有「改约束/改索引/改口径」的验收；W5 的 V2 索引调优可复用同一套路。

### L3-14 PowerShell 会把 `redis-cli --eval` 的 KEYS/ARGV 分隔符 `,` 当数组运算符吞掉（W5-P1 实证）

**现象**：手工验证 Lua 脚本
```powershell
docker exec bc-redis redis-cli -a $pw --no-auth-warning --eval /tmp/stock-prededuct.lua pm:stock:1:2 pm:prededuct:1:2 , REQ-1 30
```
脚本里所有 `ARGV` 都是 `nil`，返回 `stock-prededuct: invalid arguments reqNo=nil qty=nil`；
改用 `redis-cli --eval` 打印 `#ARGV` 得到 **0**。同一段脚本用 `EVAL "..." 2 k1 k2 a1 a2` 却完全正常。

**根因（分两层，排查时逐层剥）**：
1. **PowerShell 层**：`,` 在 PS 中是**数组构造运算符**，`a , b` 会被并成一个数组再展开，
   `redis-cli` 根本没收到那个逗号。证据：把分隔符写成字符串字面量 `','` 就恢复正常
   （`--eval /tmp/t4.lua x y ',' REQ 30` → `#ARGV=2`）。
2. **redis-cli 层（独立的一条坑）**：`--eval` **只在遇到逗号后**才开始填充 `ARGV`；
   没有逗号时**所有参数都进 KEYS**（`--eval f a b c , REQ 30` 与 `--eval f a b c REQ 30` 的
   `KEYS`/`ARGV` 分布完全不同）。所以"参数传了但脚本读到 nil"不代表 key 传错。

**修复**：手工验证 Lua 时用容器内 shell 执行，把逗号交给 `sh` 而不是 PowerShell：
```powershell
docker exec bc-redis sh -c "redis-cli -a '$pw' --no-auth-warning --eval /tmp/x.lua k1 k2 , a1 a2"
```
或完全绕开 `--eval`（本 Phase 最终采用，最稳）：
```powershell
docker exec bc-redis redis-cli -a $pw --no-auth-warning EVAL "$(docker exec bc-redis cat /tmp/x.lua)" 2 k1 k2 a1 a2
```
**判别法**：脚本报"参数为 nil"时，先在脚本首行 `return {tostring(#KEYS), tostring(#ARGV)}`
把分布打出来——`#ARGV=0` 就是本条（逗号被吞），不是脚本逻辑错。
**影响面**：所有「Windows/PowerShell 下手工 EVAL 校验 Redis Lua」的验收动作（W5 压测、W6/W7 的
幂等/限流脚本验证都会用到）。**记法**：Java 侧（Redisson）不受影响，只有命令行手工验证受影响。

### L3-15 `RScript.ReturnType` 没有 `INTEGER`，Lua 整数要用 `LONG`（W5-P1 实证）

**现象**：按印象写 `redissonClient.getScript().eval(Mode.READ_WRITE, script, RScript.ReturnType.INTEGER, keys, args)`
编译直接红：`找不到符号: 变量 INTEGER`。
**根因**：Redisson 4.8.0 的 `RScript.ReturnType` 只有 `BOOLEAN / LONG / LIST / STRING / VALUE / MAPVALUE / MAPVALUELIST`
（`javap` 实测）；Lua 脚本返回整数在 RESP 里是 `<integer>`，映射到 Java `Long`。
**修复**：`ReturnType.LONG` + 接收 `Long`，再按返回码映射成业务枚举（未识别码必须抛错，不能落成默认值）。
**顺带两条同类实证**：
1. `getScript()` **不传 codec 时用默认 JSON codec**，KEYS/ARGV 会被序列化成带引号的 JSON，
   与 `redis-cli` 直接写的 key 对不上（表现为"redis-cli 明明查不到键"）。**必须** `getScript(StringCodec.INSTANCE)`，
   读值同理 `getBucket(key, StringCodec.INSTANCE)`；
2. `redis-cli SCRIPT LOAD "<多行文本>"` 在 PowerShell 下会因参数碎片报 `wrong number of arguments`——
   与 L1-1 同源（PS 传参给外部程序的坑），不要拿它当"脚本有语法错"的证据。
**影响面**：所有用 Redisson 跑 Lua 的组件（W5 的预扣/回滚/对账修复、W6 的幂等消费都可能复用）。
**教训**：AGENTS §6.3「不猜接口」不是口号——连"枚举常量名"这种一眼就对的东西都要 `javap` 看一眼。

### L3-16 集成测试「静默跳过」= 假绿：`System.getenv()` 读不到 `-D` 系统属性（W5-P1/P2 实证，**本条已修正过一次**）

**现象**：`mvn test` 报 `Tests run: 237, Skipped: 16`——分不清是「环境不具备所以跳过」还是「代码没写」。控制台照样 `BUILD SUCCESS`。

**根因链（三层）**：
1. 测试用 `@EnabledIf("redisAvailable")` 探活，探活方法用 **`System.getenv()`** 读 `BC_TEST_REDIS_PASSWORD`；
2. 我第一版给的「正解」是 `-DargLine=-DBC_TEST_REDIS_PASSWORD=xxx` —— **这是错的**：`-D` 注入的是 **JVM 系统属性**，`System.getenv()` **读不到**（要 `System.getProperty()`）。所以探活永远返回 false → 整类 skip；
3. 更早还试过 `cmd /c "set X=... && mvn ..."`：能生效（环境变量确实传给了 mvn 子进程），但对密码这种含特殊字符的值易被 shell 解析干扰。

**真正的正解（两种，按测试的读法选）**：
```powershell
# A. 测试用 System.getenv() 读 → 用 cmd set（注意 set 与 && 之间不要空格，避免尾随空格进密码）
cmd /c "set BC_TEST_REDIS_PASSWORD=$pw&& mvn -B -ntp -pl <module> test -Dtest=XxxIntegrationTest"

# B. 测试用 System.getProperty() 读 → 用 -DargLine 注入 fork
cmd /c "mvn -B -ntp -pl <module> test -Dtest=XxxIntegrationTest ""-DargLine=-DBC_TEST_REDIS_PASSWORD=$pw"""
```
实测（2026-11-28）：A 方式 **run=16 / skipped=0 / 11.45s**（真连 Redis）；B 方式对 `System.getenv()` 探活**无效**（仍 skip）。

**根治建议（推荐，尚未实施）**：探活方法**同时**兼容两者——
```java
static String env(String k){ return System.getProperty(k, System.getenv(k)); }
```
或干脆把「探活失败」从 `skip` 改为 **`fail`**——环境没准备好就该红，而不是静默通过。

**影响面**：**所有依赖外部中间件的集成测试**（Redis/RocketMQ/MySQL 真实连接），W5-W6 会大量出现。

**纪律（比方法更重要）**：
1. 集成测试的「跳过」必须在汇报里**显式声明**，不能只报「全绿」；
2. 汇报必须贴 `Tests run / Skipped / Errors` **三个数字**，且 skip 数要能解释；
3. 怀疑测试没真跑时，看 `target/surefire-reports/*.txt`，不要只看 `BUILD SUCCESS`；
4. **主控复核时至少单独跑一次集成测试**，确认 `skipped=0`。

### L2-18 `rocketmq.producer.group` 缺失会让**整个 RocketMQ 自动装配静默跳过**（W5-P3 实证）

**现象**：material 服务启动失败——`A component required a bean of type 'org.apache.rocketmq.spring.core.RocketMQTemplate' that could not be found`。但依赖明明在 fat jar 里（`BOOT-INF/lib/rocketmq-spring-boot-starter-2.3.6.jar`），配置也有 `rocketmq.name-server`。

**根因**：`RocketMQAutoConfiguration.checkProperties()` 里有一条硬断言：
```
[rocketmq.producer.group] must not be null
```
缺这个配置时，**整个自动装配类被跳过**（不是只跳过 producer 部分），于是 `RocketMQTemplate`、`DefaultMQProducer` 全都不创建。**只配 `name-server` 是不够的。**

**排查路径（可复用）**：
1. 看 jar 里有没有依赖：`jar tf xxx.jar | grep rocketmq`
2. 看自动装配声明在不在：解压 `rocketmq-spring-boot-*.jar` 查 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
3. 看自动装配的**条件与断言**：`javap -v -cp <解压目录> org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration | grep 'must not be null'`

**修复**：
```yaml
rocketmq:
  name-server: ${ROCKETMQ_NAME_SERVER:127.0.0.1:9876}
  producer:
    group: ${ROCKETMQ_PRODUCER_GROUP:buildcloud-material-producer}   # ← 必填
```
修复后日志出现 `a producer (buildcloud-material-producer) is started`，消费者容器也正常注册。

**影响面**：所有要用 RocketMQ 的自研模块（material 已修；report/W6 若用 MQ 要同步）；模板与 `application-local.yaml` **两处都要改**（前者入库、后者本地）。

### L3-17 主控的 `git add -A` 会「回退」worker 的在途改动，让 worker 误判有并行写者（W5-P3 实证）

**现象**：worker 报告「我写的文件被改回旧内容两次，至少有两个写者」——实际上**只有它一个 worker 在跑**。
**根因**：主控（lead）在同一工作区做 `git add -A` + commit 时，会把 worker **已写入但未提交**的文件一并提交；随后如果主控又做了 `git checkout`/`git stash`/删文件等操作，worker 眼里的「自己刚写的文件」就"变回旧内容"了。**工作区是共享的，但 lead 和 worker 都在动 git，就会互相踩。**
**正解**：
1. **lead 提交前先 `git status` 看清有哪些是 worker 的在途改动**，只 `add` 自己该提交的路径，不要无脑 `-A`；
2. **worker 发现"被回退"时，先报主控确认，不要自己建 worktree 隔离**（worktree 会造出第二份副本，合并时更乱）；
3. 如果确实需要隔离，**由 lead 决定**并告知另一方的收口方式。
**影响面**：所有「lead 与 worker 共享工作区」的协作模式。这条是 L3-1（worker 不 commit）的补充——**worker 不 commit 还不够，lead 也不能 `-A` 误伤**。

### L3-18 Redis 与 DB 非事务：多写资源之间的操作顺序决定「中断态是否可恢复」（W5-P3 实证）

**现象**：统一回滚组件最初设计为「先补 DB、再还 Redis」。如果 Redis 还原失败（如明细数量不一致返回 `-2`），DB 已经补了、Redis 没还 → **库存虚高且无法自愈**。
**根因**：Redis 与 MySQL 不属于同一事务，两个写操作的顺序决定失败时留下什么状态。
**正解**：**把「最容易失败且能 fail-fast 的操作」放前面**。本例改为「**先 Redis 还原（失败即抛，DB 未动）→ 再 DB 回补**」，中断时停在「Redis 已还、DB 未还」，可由对账 Job 检出并修复（比反向的库存虚高安全）。
**推广**：任何「缓存 + DB」双写场景，先想清楚 **失败时停在哪个中间态、那个中间态能不能被对账发现**。
**影响面**：W5-P4 对账 Job、W6 分片迁移、W7 向量库与 MySQL 双写。

### L3-19 H2 的 `MODE=MYSQL` 拼写大小写敏感，且不同模式对 `SELECT ... FOR UPDATE` 支持不同（W5-P3 实证）

**现象**：单测里走行锁的用例全红，报 H2 不支持 `FOR UPDATE`；而 W4 的代码注释说「H2 支持」。
**根因**：H2 连接串写的是 `MODE=MYSQL`（全大写）。H2 的兼容模式名实际是 **`MySQL`**（驼峰），大小写不匹配时会**静默退化为 REGULAR 模式**，于是 MySQL 专有语法（`FOR UPDATE`、`ON DUPLICATE KEY UPDATE`、`LIMIT a,b`）支持不全。
**正解**：`MODE=MySQL`（**精确大小写**）。改后 16 个 Redis 集成测试 + 全部行锁用例通过。
**影响面**：所有 H2 单测配置（`application-unit-test.yaml`）。**排查方法**：如果某个 MySQL 语法在 H2 里报"不支持"，先检查 `MODE=` 的拼写，而不是怀疑代码。

### L3-20 对账修复的「顺序耦合」：把某维度排除出某个判定后，造成排除的那类修复必须在同一轮内收口（W5-P4 实证）

**现象**：对账 Job 的 4 个用例红，其中最关键的一条是**幂等用例**：同一批差异连跑两轮，第二轮应为 0 条，实测 `D1=0 D2=0 D3=1`。另有一条 `SUM(stock_log.quantity)=130` vs `available_qty=100`。

**根因（两个独立缺陷，都不会被"单个修复动作看起来对"发现）**：

1. **被排除的量差没有负责人**。检测阶段的设计是"有 D1/D2 的维度不参与 D3 判定"（否则告警里全是重复计数）。但 D1 和 D2 修复对两侧的影响方向**相反**：
   - D1 补扣：DB 降、Redis 不变 → 两侧**自然相等**（所以"排除"是对的）；
   - D2 回补：DB 涨、Redis 不变 → 两侧**必然差一个回补量**（"排除"让这个差**永远没人修**，只能等下一轮 D3）。
   于是"一次修复制造一个新差异"，第二轮必然再报一条 D3——**幂等性直接破产**。
2. **冲正流水的符号搞反**。原实现"删掉 -30 的脏流水 + available 加回 30 + 写一笔 +30 冲正"。直觉是"三笔互为逆运算所以平"，实测 `SUM=130`。**把符号代进数字算一遍**立刻就能看出来：删掉一条**负数**流水等价于 SUM **加** 30，回补又是加 30，两个 +30 已抵消，再写正数冲正就多一份。

**正解**：
- D2 修复收敛为两段、且第二段紧跟第一段：**① 删脏流水 + `available_qty += qty`（不写冲正）→ ② 同轮把 Redis RESET 到新 DB 值并重建在途明细**（`alignRedisAfterD2`）；
- 顺序不能反（与 L3-18 同源）：DB 先、Redis 后，失败停在"DB 已对、Redis 落后"，下一轮 D3 能自愈；反过来是超卖方向；
- 用 RESET（绝对口径）而不是 `INCRBY`：增量只在"Redis 与 DB 之差**恰好等于**这笔量"时正确，而 D2 的成因本身就是两侧已漂移，增量会把旧漂移原样留下且**看起来修好了**。

**推广**：这条是 L3-18 的补充——L3-18 讲"两个写资源的顺序"，本条讲**多个判定规则之间的顺序耦合**：
> 只要某类差异被"排除出另一个判定"，就必须回答"排除掉的那个偏差由谁补平、在什么时候补平"。
> 答案是**造成它的那一类修复，在同一轮内**。指望"下一轮兜底"只能作为**意外**的保险，不能当**设计路径**。

**验证方式（可复用）**：这类"跨阶段耦合"的 bug，单看每个方法都正确，**必须用"连跑两轮断言第二轮=0"的幂等用例**才能钉住。造一条就够，但必须有。

**影响面**：W5-P4 对账 Job、W6 分片迁移（分片后每个分片内部同样适用）、任何"先检测分类、再分类修复"的批处理（如数据修复脚本、补偿 Job）。

### L3-21 `Math.floorMod` 的分片归属与直觉相反：序号 1 拿到的是 projectId=1，不是 0 号片（W5-P4 实证）

**现象**：分片用例 `testShard_onlyProcessesOwnShard` 一直红，报"0 号片应校正项目 1 的 Redis 期望 100 实际 80"，让人以为是分片过滤逻辑写错（多扫/漏扫）。

**根因**：**分片代码是对的，是断言写错了**。`Math.floorMod(1, 2) == 1`，所以 `projectId=1` 属于 **1 号片**；而用例按"奇数→0 号片"的直觉把期望写反了。
（用 `Math.floorMod` 而不是 `%` 只影响**负数** projectId 的语义；对正数两者相同，所以这条与"用 floorMod 还是 % "无关。）

**正解**：写分片用例时**不要手推归属**，让"归属"这件事自己显现：
```java
assertEquals(1, reconcile(0, 2).getScannedRows());   // 先断言扫描行数（这一条不受归属直觉影响）
assertQty("80", redis(p1));                          // 再断言"没被我碰的那个还是原值"
```
或者干脆用 `projectId = 0/1` 之外的值，并在注释里写明 `floorMod` 的结果。

**影响面**：W6 分库分表的按 projectId 路由、任何 `shardIndex = hash % total` 的调度/扫描（对账 Job、数据迁移脚本）。**纪律**：测试红了先分清是"实现错"还是"期望值错"——这次是后者，改实现只会把正确的代码改坏。

### L3-23 H2 上验证 ShardingSphere 分片：**同一 catalog 下的多个 schema 不被识别**，必须「每片一个 H2 database」（W6-P2 实证）

**现象**：「用 H2 模仿单机多 schema 的 4 个逻辑库」听起来很自然：
```java
// 直觉做法
CREATE SCHEMA pm_log_0; CREATE TABLE pm_log_0.bc_stock_log_0 (...);
jdbc:h2:mem:test;MODE=MySQL;DATABASE_TO_LOWER=TRUE
```
结果 ShardingSphere 启动成功、规则加载成功，但**每一条 SQL** 都报
`java.sql.SQLException: Table or view 'bc_stock_log' does not exist`。

**根因**（用反射读 ShardingSphere 内部元数据确认）：它的 storage unit 元数据按 **database(catalog)** 聚合。
同一个 H2 catalog 下的多个 schema，既不在"逻辑库"清单里、也没被登记成可路由节点，最终
`ShardingSphereDatabase.getAllSchemas()` 返回的 schema 里 **`tables=0`**——于是所有 SQL 都找不到表。
换成 `DATABASE_TO_LOWER=TRUE`、大写 schema 名、显式 `actualDataNodes` 全枚举，**都不起作用**（三个变体都试过）。

**正解**：让每个逻辑库 = **一个独立的 H2 database**（各自一个 `jdbc:h2:mem:bc_shard_0..3` URL），
表直接建在各自的默认 schema 上：
```java
// 每个分片库一个 H2 mem database
"jdbc:h2:mem:bc_shard_" + i + ";MODE=MySQL;DB_CLOSE_DELAY=-1"
// 连接时不指定 schema，ShardingSphere 看到的仍是 4 个独立的 dataSource + 每库 8 表
```
实测（`StockLogShardingRoutingIntegrationTest` 6 例全绿）：
```
INSERT ... VALUES (11, 1, ...)  → Actual SQL: pm_log_1 ::: INSERT INTO bc_stock_log_0 (...)
INSERT ... VALUES (12, 4, ...)  → Actual SQL: pm_log_0 ::: INSERT INTO bc_stock_log_1 (...)
INSERT ... VALUES (14, 31, ...) → Actual SQL: pm_log_3 ::: INSERT INTO bc_stock_log_7 (...)
```
「每片一个 database」与「单机多 schema」在**路由语义上等价**（都是 N 个独立 dataSource + N 张表），
跨库归并与 SQL 改写路径与真实多库一致，所以用它验证分片是正确的。

**顺带实证（顺手把 commit 里的注释一起纠了）**：H2 的 `CREATE SCHEMA x` 在 `MODE=MySQL` 下
会把 schema 的 **catalog** 也改成 `x`——所以上面那条"直觉做法"连 `information_schema` 查询都会错位。
**排查方法**：拿不到表时，先把 `ContextManager → MetaDataContexts → ShardingSphereDatabase` 的
`getAllSchemas()` / `getAllTables()` 打出来，看是"没加载"还是"加载了但名字不匹配"。

**另一条顺带结论（决定了守卫该放哪一层）**：ShardingSphere 对**缺分片键**的查询**不会拒绝**，
而是把 `SELECT COUNT(1) FROM bc_stock_log` 改写成 4 库 × 8 表的 `UNION ALL` 全量扫再归并，并**成功返回**。
所以「必须带项目条件」这条 spec 要求**不可能靠中间件配置实现**，必须在应用侧（Service/Mapper/算法）显式拒绝。
已用 `testMissingShardingKeyIsBroadcastByShardingSphere` 把这个行为锁成回归用例——它不是"期望行为"，
是"为什么守卫必须在应用侧"的证据。

**影响面**：所有"用 H2 验证分片/多库"的测试；所有以为"配了分片键，无限定查询会报错"的错误预期。
**纪律**：中间件的行为要**实测**后再写进设计文档与代码注释，不要按官方文档的直觉描述下结论。
### L3-22 ShardingSphere 只解析第一条 SQL 就抛 `ATN; Could not deserialize ATN with version 4 (expected 3)`——根因在 **Seata 传递的 antlr4 4.8**（W6-P2 实证）

**现象**：W6-P2 引入 ShardingSphere-JDBC 5.5.3 后，DataSource 能启动（日志 `Standalone mode started successfully`），但**任何一条 SQL**（连 INSERT 都是）立刻抛：
```
UnsupportedOperationException: java.io.InvalidClassException:
  org.antlr.v4.runtime.atn.ATN; Could not deserialize ATN with version 4 (expected 3)
```
第一反应会怀疑"ShardingSphere 与 Spring Boot 3.5 不兼容""MySQL 方言包没引""规则配错"——**全错**，改配置改不出来。

**根因**（`mvn dependency:tree` 实证）：版本冲突的一方**不是** ShardingSphere，而是 W6-P1 刚引入的 Seata：
```
seata-spring-boot-starter 2.6.0 → seata-all 2.6.0 → seata-sqlparser-antlr → org.antlr:antlr4:4.8
                                                        → antlr4-runtime 4.8（SERIALIZED_VERSION = 3）
shardingsphere-parser-sql-engine-mysql 5.5.3  ← 用 antlr4 4.13.2 工具链生成（ATN 序列化版本 = 4）
```
Maven 的 near-wins 仲裁把 4.8 放到 classpath 上，于是 ShardingSphere 的语法解析器一加载就炸。
**这是二进制兼容问题，不是配置问题**——ANTLR 的 ATN 序列化格式在 4.9→4.10 之间从 3 升到 4，双向不兼容。

**实测常量**（不要凭记忆，直接跑一遍）：
```java
System.out.println(org.antlr.v4.runtime.atn.ATNDeserializer.SERIALIZED_VERSION);
// 4.9.3 → 3；4.10.1 / 4.13.1 / 4.13.2 → 4
```

**正解**：在**本项目 BOM**（`yudao-dependencies`）里把 `antlr4-runtime` 统一提到 **4.13.2**：
```xml
<antlr4-runtime.version>4.13.2</antlr4-runtime.version>
<!-- dependencyManagement -->
<dependency>
  <groupId>org.antlr</groupId><artifactId>antlr4-runtime</artifactId>
  <version>${antlr4-runtime.version}</version>
</dependency>
```
* 为什么不是 4.10.1：能跑，但 `parser-mysql` 是 4.13.2 生成的，运行期会**持续**打印
  `ANTLR Tool version 4.13.2 ... does not match the current runtime version 4.10.1`；
* 为什么不是更高（4.13.3+）：没验证过，不引入未测版本。

**风险与回归要求（必须一起记）**：Seata 的 SQL 解析用于 undo **脏写检测**（`client.undo.data-validation` / `sql-parser-type`，本项目**未启用**），所以把 antlr 提到 4.13.2 对 Seata 当前无影响；但**将来开启 undo 数据校验时必须回归**这条仲裁。因此 W6-P2 起要求「Seata AT 全链路单测 + 分片单测」**同批跑绿**。

**排查方法（下次遇到类似"第一条 SQL 就炸"）**：
1. 先看异常是不是 `InvalidClassException` / `NoSuchMethodError` / `AbstractMethodError`——这三类是**版本错配**的指纹，改配置无用；
2. `mvn dependency:tree -Dverbose` 找**同一 groupId 的多个版本**，重点看**新引入框架之前就已存在**的传递依赖（这次是 Seata，不是 ShardingSphere）；
3. 用 `javap`/`jar tf` 确认 jar 里的类**签名**，不要只看版本号。

**影响面**：任何"解析引擎 + 另一套解析引擎"同时在 classpath 上的场景（SQL 解析、JSON、YAML、Groovy、Lombok 与编译器）。**纪律：引入解析类框架前，先跑一遍 `dependency:tree` 看有没有别的框架把同族运行时钉在低版本。**
### L2-19 基座 `yudao-spring-boot-starter-protection` 已自带限流，不必引 Sentinel（W5-P5 实证）

**背景**：spec §6.1 写的是「网关 Sentinel 限流」，但**基座全仓 pom 无任何 sentinel 坐标**（W1 读码结论）。若直接照 spec 引 Sentinel，需要：`sentinel-spring-webmvc-v6x-adapter` + 控制台 + 规则持久化（Nacos datasource），是一笔不小的引入成本。

**实证发现（先查再引依赖，AGENTS §6.4）**：基座有 `yudao-spring-boot-starter-protection`，AutoConfiguration 已注册 4 个组件：
- **`@RateLimiter`** —— 基于 **Redisson `RRateLimiter`（分布式令牌桶）**，支持 5 种 Key 解析器（默认/用户/IP/节点/**SpEL 表达式**），超限抛 `TOO_MANY_REQUESTS` + 可自定义 message；
- Idempotent（幂等）、Lock4j（分布式锁）、ApiSignature 也在其中。

**结论**：「接口级限流」用基座 `@RateLimiter(keyResolver=Expression, keyArg="#materialId")` 即可；**热点参数限流**再叠加一个 Redis+Lua 计数器（本模块自研 `HotspotRateLimiter`）。
**代价（如实记）**：Sentinel 特有的**熔断降级、规则可视化配置、Nacos 规则持久化、簇点链路监控**当前没有；生产环境仍应上 Sentinel。

**教训**：**遇到「spec 要求 X」时，先查基座有没有等价能力**——这不仅省依赖，还能在面试里讲「为什么没有盲从文档」。

### L2-20 Seata 2.6 的坐标与版本不在 Spring Cloud Alibaba BOM 里

**现象**：想用 Seata AT，按直觉加 `spring-cloud-starter-alibaba-seata` 或 `io.seata:seata-spring-boot-starter` → 解析失败或拉不到。
**根因**：① Spring Cloud Alibaba 2025.0.0.0 的 BOM **不托管** `org.apache.seata` 坐标；② Seata 2.x 已从 `io.seata` 迁移到 **`org.apache.seata`**，旧坐标是 1.x 的。
**正解**：用 `org.apache.seata:seata-spring-boot-starter`，**版本必须显式声明**（本项目在 `yudao-dependencies` 里加了 `seata.version=2.6.0`，依据是基座自带的 `script/seata/dependencies.xml`）。
**两个自研服务都要显式声明 starter**（与 L2-4/L2-15/L2-18 同源：optional 不传递）。
**影响面**：W6-P1 及任何要接 Seata 的模块。

### L2-21 Seata `@GlobalTransactional` 的三个隐形前提（漏一个就"看着没报错、其实没回滚"）

**实证踩点**：
1. **注解要加在「被 Spring 代理的 @Service 类」上** —— Seata 2.6 **不增强 `@Bean` 工厂方法**，加在 `@Bean` 返回的对象上无效；
2. **XID 必须能跨服务传递** —— 服务间调用（Feign/HTTP）要带 `TX_XID` 请求头。**XID 传丢的表现极其隐蔽**：project 侧会起一个**独立**本地事务并**正常提交**，主事务回滚时它不会跟着回滚，而日志里只有一条 WARN；
3. **参与方必须开启数据源代理**（`seata.enable-auto-data-source-proxy=true`，默认开），否则业务 SQL 不会被拦截、也不会写 undo_log。

**验证纪律**：**不能只看「有没有抛异常」**，必须查两样东西——① 两个库的数据是否都回滚了；② `undo_log` 里是否有记录（提交后会被清理，回滚后反而能看到）。

### L2-22 MyBatis-Plus `updateById` 会**静默忽略 null 字段**——"清空某一列"永远不生效

**现象**（W6-P3 单测实证）：`retryJob` 用 `updateById(DO)` 把 `progress` 置 null 表示"清空断点"，
单测断言"人工重试后 progress 为 null"**直接红**：`expected: <null> but was: <{"shards":{"0":...}}>`。
**根因**：MyBatis-Plus 默认 `FieldStrategy.NOT_NULL`——**null 字段不进入 SET 列表**，
于是 `setProgress(null)` 生成的 SQL 里根本没有 `progress = NULL` 这一项，字段保持原值。
**修复**：要"把某列置空"必须走**显式 SQL**（`@Update("UPDATE ... SET progress = NULL, ... WHERE id = ? AND status = ?")`），
顺便还能把 CAS 条件带上，比无条件 updateById 更安全。
**影响面**：所有"用 DO 的 null 语义表达清空"的写法——状态机重置、解绑关联、清空失败原因/文件地址。
**通用教训**：ORM 的便利是有条件的；**"框架帮我写 SQL" 时必须验证 SQL 真的长成你以为的样子**，
最快的办法就是写一条断言库值的单测（这也是 L3-10 的另一面）。

### L2-23 服务间 Feign 调用：调用方**无 `tenant-id` 头**时，被调方要自己兜底租户 0

**现象**（W6-P1/P3 均涉及）：XXL-Job / 运维脚本触发 → 报表或成本累加接口 500，堆栈是
`NPE: TenantContextHolder 不存在租户编号`。
**根因链**：`TenantRequestInterceptor`（Feign 出口）**只在 `TenantContextHolder` 有值时才加 `tenant-id` 头**
（不是加 0）；被调方 `TenantContextWebFilter` 见无头就不设置上下文；随后 `TenantBaseDO` 的实体在
`getRequiredTenantId()` 处 NPE。
**修复**：数据归属方的 RPC Controller 显式 `TenantUtils.execute(有头用头 / 无头用 GLOBAL_TENANT_ID(0), ...)`。
本项目是**单租户部署**，所以"无头 = 租户 0"是正确业务语义，不是"跳过租户校验"。
**影响面**：所有被定时任务/消息消费间接调用的 RPC（报表数据源、成本归集、对账）。

### L2-24 `@FeignClient` 接口上的 **default 方法不会被代理**——调它会变成调用方本地执行

**现象**（W6-P3 编译期即暴露）：想用基座 `FileApi.createFile(byte[] content, String name, ...)`
这个便捷重载上传导出文件，报 `incompatible types: String cannot be converted to CommonResult<String>`。
**根因**：`FileApi` 里那几个多参数 `createFile(...)` 是 **default 方法**（内部 `getCheckedData()` 会就地抛异常）；
Feign 只为**抽象方法**生成 HTTP 调用代理，default 方法调用落在调用方 JVM 里，
既不会发请求，其错误语义（抛异常）也绕过了调用方自己的错误码与日志。
**修复**：RPC 调用只调**接口上的抽象方法**（本例是 `createFile(FileCreateReqDTO)`），自己判 `code != 0`。
**影响面**：任何依赖基座 api 包便捷重载的调用方（`FileApi`、部分 Api 的 default 包装方法）。

### L2-25 基座 Excel 已从 EasyExcel 迁移到 **Apache Fesod**（坐标与包名都变了）

**现象**：写流式导出时 `import com.alibaba.excel.EasyExcel` 找不到；
按 EasyExcel 印象写 `org.apache.fesod.sheet.enums.ExcelTypeEnum` 也报"找不到符号"。
**根因**：基座 `yudao-dependencies` 里 Excel 组件是 **`org.apache.fesod:fesod-sheet:2.1.0-incubating`**
（EasyExcel 捐赠 Apache 后的产物），包名是 `org.apache.fesod.sheet.*`；
且 `ExcelTypeEnum` 在 **`org.apache.fesod.sheet.support`**，不在 `...enums`。
**正解**：用 `FesodSheet.write(file).excelType(ExcelTypeEnum.XLSX).inMemory(Boolean.FALSE)...build()`，
`inMemory(false)`（默认值）才是"已写行落磁盘临时文件"的流式模式；
**但仅换库不够**——必须复用同一个 `WriteSheet` 分多次 `write(小批)`，一次性 `doWrite(全量 List)` 照样把全部数据挂在内存里。
**实测**：10 万行 × 5 列流式写出 3.0MB xlsx，写完后堆增长为负（`ReportExcelStreamWriterMemoryTest`）。
**影响面**：所有做导入导出的模块；注意别照抄网上 EasyExcel 的包名。

### L2-26 多租户插件只保证"**有** tenant-id 头"时的隔离；调度/脚本入口（无头）要自己比对 tenant_id

**实证（W6-P3 评审）**：`bc_report_job` 的"人工重试"接口若按 id 无条件更新，
在**无 `tenant-id` 头**（调度器/脚本调用）时多租户插件不会追加 `WHERE tenant_id = ?`，
于是能改到**别的租户的任务**。R-8（DO extends TenantBaseDO）只保证"有租户头时条件生效"，
**不保证"无头时安全"**——这两件事常被混为一谈。
**正解**：凡是在服务层按主键改数据的运维/调度入口，都要**先用上下文租户比对行上的 tenant_id**，
不一致按"记录不存在"处理（不泄露"存在但属于别人"）。
**影响面**：retry / trigger / 对账修复 / 任何后台管理脚本入口。

### L2-27 分片数据源**不能做成 Spring bean**：`@ConditionalOnMissingBean(DataSource.class)` 会因此跳过基座主数据源（W6-P5 实证，三次尝试）

**现象**：`buildcloud.material.sharding.enabled=true` 时 material 的所有非 `bc_stock_log` 表 SQL 全部
`TableNotFoundException`，`POST /create` 直接 500；`sharding.enabled=false` 则完全正常。

**根因链（用 `--debug` 的条件评估报告一次看清）**：
```
DynamicDataSourceAutoConfiguration#dataSource: Did not match:
  - @ConditionalOnMissingBean (types: javax.sql.DataSource; SearchStrategy: all)
      found beans of type 'javax.sql.DataSource' stockLogShardingDataSource
```
基座主数据源 bean 是无参 `@ConditionalOnMissingBean`（**按 `javax.sql.DataSource` 类型判空**）。
只要容器里存在**任何一个** `DataSource` 类型的 bean，它就不会被创建——哪怕那个 bean 是 `@Lazy`、
哪怕它的声明类型更窄（`ShardingSphereDataSource`），条件评估照样能"看见"它。

**三次尝试与各自的失败方式（都很隐蔽：启动成功、第一条业务 SQL 才炸）**：

| 尝试 | 写法 | 结果 |
| --- | --- | --- |
| ① | `@Bean DataSource stockLogShardingDataSource(...)` | 基座 dataSource 被跳过 → MyBatis 拿到 ShardingSphere → 全表 500 |
| ② | 返回类型改窄成 `ShardingSphereDataSource` | 基座判空通过了，但 `MybatisPlusAutoConfiguration` 的 `@ConditionalOnSingleCandidate(DataSource.class)` 看到"两个候选、都没 @Primary"→ 自动装配**静默不装配**；再补 `@Primary` 后 `SqlSessionFactory` 直接绑到 ShardingSphere → 又回到全表 500 |
| ③ | 去掉 `@Primary`、加 `@Lazy` | **仍然 500**；条件评估报告显示判空依旧命中（`@Lazy` 挡不住类型探测） |

**正解**：分片数据源**不做成 bean**，改成普通组件持有（本项目是 `StockLogShardingDataSourceFactory`：
`ObjectProvider` 延迟取配置 + 双检锁懒建 + 实现 `AutoCloseable` 供容器销毁），需要它的地方按普通 Java 对象用。
再加一条**启动期断言**（`SmartInitializingSingleton` 里检查"容器里必须有基座主数据源、且不能是 ShardingSphere"），
把"装配错位"从运行时 500 提前成启动失败。

**影响面**：任何"想给某个组件加一个独立数据源、又不想动摇主数据源"的场景（本仓另见 report 模块的只读取数）。
**通用教训**：Spring Boot 自动配置里**按类型**的 `@ConditionalOnMissingBean` / `@ConditionalOnSingleCandidate`
对"引入了第二个同类型 bean"极其敏感；判断"为什么某个自动配置没生效"，**别猜，开 `--debug` 看条件评估报告**——
它会把"是哪个 bean、用什么判据、被哪个条件挡住"一行一行写出来，比读源码猜半天快得多。

### L2-28 「状态对」≠「业务做完」：MQ 消费者的幂等闸门不能只看单据状态（W6-P5 实证，3390 单只扣 1 单）

**现象**：V2 压测 3390 张「已扣减(2)」单据里只有 **1 张**真写了扣减流水；DB 库存 12 分钟停在期初
（`version=0`），Redis 却已扣 3390；日志里 `[deduct][V2 扣减完成]` **0 条**，`StockLogMapper.insert`
成功 241 次、`deductCas` 影响 0 行 241 次。**没有任何异常**。

**根因**：消费者里两处"静默 ACK"的提前 `return`——
`单据查不到 → return`、`单据已是已扣减(2) → return`。
后者的语义是"我已经处理过了"，但**「单据状态是 2」并不等价于「本次扣减真的落库了」**：
V2 的提交接口是「客户端超时 + 重试」形态，同一条消息重复投递时，
后到的消息看到状态 2 就 ACK；而先到的那条此时 `deductCas` 影响 0 行 → 抛错 → 整笔回滚。
最终状态由其中一条推到 2，库存与流水却被撤掉了 —— 且全程无异常。

**正解**：幂等判据升级为**「单据状态 + 本单本物料的落库事实 + 数量级一致」**三步：
① 状态是已扣减及之后；② 本单本物料确有扣减流水；③ `Σ|流水 quantity| == 单据明细 quantity 合计`。
任一条不成立就**抛错进死信**，绝不静默 ACK。只加 ② 不够：明细 30、流水只有 -1 时"有流水"成立，
29 会被永久少扣（这一点是 code-reviewer 评审时补出来的）。

**为什么"补一条真 MQ + 真库集成测试"是必须的**：H2 + 直接调 Service 的单测证明不了
"消费线程的租户上下文 / 消息到底有没有被消费 / 三方是否同一个事务"——本缺陷恰好落在这些缝隙里。
补测试时还实测到：**测试类自己不是 HTTP 请求，没有 `TenantIdContextWebFilter`**，
清理 SQL 直接报 `NPE: TenantContextHolder 不存在租户编号`——这从反面证明了"消费线程必须有租户上下文"，
也提醒"用 MyBatis 做测试清理"会依赖被测的租户机制，清理应走 `JdbcTemplate`。

**影响面**：所有 MQ 消费者（material 扣减 / 超时关单、report 异步导出）、所有"用状态字段当幂等键"的链路。
**通用教训**：幂等闸门要断言**业务事实**（落库了什么），而不是只断言**流程状态**（走到哪一步）；
并且"静默 ACK"永远比"抛错重投"更危险——后者至少会在死信里现身。

---

### L3-25 RocketMQ 事务消息"静默不投递"的两个叠加根因：**Broker 直接内存耗尽** + **本地事务缺租户上下文**（W5-P2/W6-P5 实证，已闭环）

**现象（极具误导性）**：`sendMessageInTransaction` 返回 SEND_OK + COMMIT_MESSAGE，消费者正常注册，但业务 topic 的 offset 不增长、消费者永远收不到消息；`RMQ_SYS_TRANS_HALF_TOPIC` 持续堆积。同环境**延时消息完全正常**（不走回查），极易误判为"事务消息功能坏了"。

## 根因一：Broker `MaxDirectMemorySize` 太小（**环境问题，最终真凶**）

容器里 `JAVA_OPT_EXT=... -XX:MaxDirectMemorySize=128m`。Broker 的 `TransactionalMessageCheckService` 每次回查要分配 ~4MB direct buffer，几十次回查后耗尽：

```
java.lang.OutOfDirectMemoryError: failed to allocate 4259840 byte(s) of direct memory
(used: 131792896, max: 134217728)
  at TransactionalMessageServiceImpl.putBackToHalfQueueReturnResult(TransactionalMessageServiceImpl.java:485)
  at TransactionalMessageServiceImpl.check(TransactionalMessageServiceImpl.java:301)
```

**为什么难查**：这个异常打在容器内 `rocketmqlogs/transaction.log`，**不出现在 docker logs**；客户端只看到"消息没来"。half 消息因回查失败被反复放回队列，永远无法转正。

**修复**：`JAVA_OPT_EXT` 的 `MaxDirectMemorySize` 提到 **256m**（`docker/middleware.yaml`）。改后立即恢复。

**排查动作（下次直接照做）**：
```bash
docker inspect bc-rmq-broker --format '{{json .Config.Env}}' | grep JAVA_OPT_EXT
docker exec bc-rmq-broker tail -50 /home/rocketmq/logs/rocketmqlogs/transaction.log
docker exec bc-rmq-broker sh -c 'cd /home/rocketmq/rocketmq-5.3.1 && sh bin/mqadmin consumerProgress -n rocketmq-namesrv:9876 -g <consumer-group>'
```
判断要点：`#Diff` 不为 0 且 `#LastTime` 不更新 → Broker 侧没转正；对照 transaction.log 找 `OutOfDirectMemoryError`。

> 注意 `mqadmin` 必须传**容器内可达的 namesrv 地址**（`rocketmq-namesrv:9876`）；传 `127.0.0.1:9876` 会报 `connect to null failed`。

## 根因二：本地事务回调线程缺租户上下文（**代码问题**，同一故障链上的另一环）

`executeLocalTransaction` 跑在 RocketMQ 客户端回调线程，`TenantContextHolder` 是空的。监听器靠 `message.getHeaders().get(HEADER_TENANT_ID)` 恢复，但生产者原来只写 payload **没写 header** → tenantId=null → `markSubmitted` 的 DB 更新抛 `TenantContextHolder 不存在租户编号` NPE → 本地事务返回 ROLLBACK → half 消息被丢弃。

**修复**（`RequisitionDeductMessageProducer#send`）：发送时显式
`builder.setHeader(HEADER_TENANT_ID, String.valueOf(TenantContextHolder.getTenantId()))`；
且 tenantId 为 null 时**直接拒绝发送**（否则本地事务必然失败、消息被丢，表现为"提交成功但库存永不扣"）。

## 修复后的端到端验证（真库 + 真 MQ）

```
submit → status=1（已提交，等消费）
15s 后：单据 status=2 / 库存 1000000→999900（version=1）/ 流水 1 条 -100 / Redis 999900
→ 单据数 == 流水数 == 扣减量 == Redis 扣减量，四方一致
```

**教训**：`sendMessageInTransaction` 返回 COMMIT **不等于**消息已投递——它只表示客户端本地事务提交成功；Broker 侧转正失败会被完全吞掉。排查 MQ 事务消息必须**同时看三处**：客户端日志、Broker 的 `transaction.log`、`consumerProgress` 的 Diff。

---
### L2-29 往容器里注册第二个 `DataSource` bean 会**静默掀掉**基座主数据源（W6-P2 / W7-P1 两次实证，踩了三回）

**现象**：容器里只剩 `[aiVectorDataSource]`/`[stockLogShardingDataSource]`，基座 `DynamicDataSourceAutoConfiguration` 的 `@ConditionalOnMissingBean(DataSource.class)` 判定「已存在」→ 跳过装配 → **所有业务 SQL 打错库**，表象是「表不存在」，日志里没有任何报错。

**三次尝试全部失败的记录（重要，下次别再试）**：

| 尝试 | 结果 |
| --- | --- |
| `@Bean` 返回 `DataSource` | ❌ 条件触发 |
| `@Bean` 返回 `HikariDataSource`（更具体的类型） | ❌ 仍然触发——`@ConditionalOnMissingBean` 匹配的是**运行时 bean 类型**，子类也算 |
| 加 `@Lazy` | ❌ 无效——条件评估在 bean **定义注册**阶段，与实例化时机无关 |
| 加 `@Primary` | ❌ 无效——`@Primary` 只解决注入歧义，不解决**存在性判断** |
| **改用工厂（不进容器）+ `JdbcTemplate` 手动 new** | ✅ **唯一可行** |

**正解**：数据源用 `@Component` 工厂类懒建（`volatile` + 双检锁），`JdbcTemplate` 也由工厂提供，**完全不注册 `DataSource` 类型的 bean**。W6-P2 的 `StockLogShardingDataSourceFactory` 与 W7-P1 的 `AiVectorDataSourceFactory` 都是这个模式。

**必须配套的守卫**：写一个 `SmartInitializingSingleton`，在 `afterSingletonsInstantiated()` 里断言 `dataSource` bean 存在且类型含 `DynamicRoutingDataSource`。**W7-P1 开发时这个守卫当场拦住了初版的错误**，否则会拖到第一个业务请求才暴露。

### L1-9 PG 容器的 `pg_hba.conf` 对容器内 127.0.0.1 是 `trust`，所以「密码验证」会给出假阳性（W7-P1 实证）

**现象**：`docker exec -e PGPASSWORD=$pwd bc-postgres psql -h 127.0.0.1 -U buildcloud` 成功，于是以为密码正确；但 JDBC 从**宿主机**（172.x）连进来走 `scram-sha-256`，报 `password authentication failed`。

**根因**：官方 postgres 镜像的 `pg_hba.conf` 默认：
```
local   all  all  127.0.0.1/32  trust      ← 容器内走这个
host    all  all  all           scram-sha-256  ← 外部 IP 走这个
```
容器内 `docker exec` 连 127.0.0.1 命中 `trust` 规则，**根本不校验密码**——所以「能连上」不能证明密码对。

**验证密码是否真对的正法**：
```powershell
# 必须用一个错误密码去试：如果错密码也能连上，说明走的是 trust，验证无效
docker exec -e PGPASSWORD=wrongpassword bc-postgres psql -h 127.0.0.1 -U buildcloud -d buildcloud_ai -c "SELECT 1"
```
**修复**：用容器内 trust 连接重置密码到 `.env` 里的值
```bash
docker exec bc-postgres psql -U buildcloud -d buildcloud_ai -c "ALTER USER buildcloud WITH PASSWORD '<.env 里的值>';"
```

**影响面**：任何「容器内验证通过、但应用连不上」的数据库认证问题，都要先排除这个假阳性。

### L3-26 `BaseDbUnitTest` 的内嵌 Application 属性源很窄，yaml 占位符可能解析不到系统环境变量（W7-P1 实证）

**现象**：`application-unit-test.yaml` 里写 `password: ${POSTGRES_PASSWORD:}`，用 `cmd /c "set POSTGRES_PASSWORD=xxx&& mvn test"` 注入；`mvn -X` 的调试日志明确显示 `env.POSTGRES_PASSWORD: xxx`（环境变量**在**），但 `Environment.getProperty()` 拿到的是空 → 连接失败。

**为什么**：`BaseDbUnitTest` 用的是极简内嵌 `Application` 类（只装配 MyBatis + 数据源），属性源上下文与完整 `@SpringBootTest` 不同，占位符对系统环境变量的解析行为不可靠。

**两个连带教训**：
1. **不要用裸 `@SpringBootTest` 跑单测**——它会加载完整 `XxxServerApplication`，走 Nacos 拉配置，把 `application-unit-test.yaml` 的本地配置覆盖掉，还慢。
2. **需要读环境变量的组件，在代码里加一层 `System.getenv()` 兜底**（本项目的 `AiVectorDataSourceFactory` 就是这么做的），不要完全依赖 `@Value`/`Environment` 占位符解析。
3. 每个用 `BaseDbUnitTest` 的模块**必须自带 `src/test/resources/sql/clean.sql`**（内容可以是注释 + `SELECT 1`），否则每个用例结束时抛 `ScriptStatementFailedException`——`@Sql` 是硬依赖文件存在。

---
### L2-30 Tika 3.x 移除了 `Metadata.TITLE/AUTHOR/RESOURCE_NAME_KEY` 等常量（W7-P2 实证）

**现象**：`import org.apache.tika.metadata.Metadata` 后写 `Metadata.TITLE` 编译报「找不到符号」。

**根因**：Tika 3.x 把这些常量统一迁到 `TikaCoreProperties` 类里，`Metadata` 上只剩少量键。

**解法**：直接用**标准键名字符串**，避免绑死具体版本的常量类：
```java
metadata.set("resourceName", fileName);   // 原 Metadata.RESOURCE_NAME_KEY
metadata.get("dc:title");                 // 原 Metadata.TITLE
metadata.get("dc:creator");               // 原 Metadata.AUTHOR
```
**教训**：三方库**大版本升级会移动常量**。用字符串键反而更稳（元数据键名是 Dublin Core 标准，跨版本不变）。

### L2-31 `tika-parsers-standard-package` 与 `feign-okhttp` 的传递依赖都是 optional，**不传编译 classpath**（W7-P2 实证）

两次连续踩同一个坑（L2-4 的第 N 次复现）：

| 依赖 | 现象 | 解决 |
| --- | --- | --- |
| `tika-parsers-standard-package` | 编译报 `org.apache.tika.parser` 不存在 | **显式声明 `tika-core`**（聚合包把 core 标成 provided/optional） |
| `feign-okhttp` → `okhttp` | 编译报 `okhttp3` 不存在 | **显式声明 `okhttp`** |

**规律**：只要代码里直接 `import` 某个第三方类，就**必须**在本模块 pom 显式声明它——不能依赖别人的传递依赖，尤其是 `optional`/`provided` 作用域。
**排查命令**：`mvn dependency:tree -pl <module> -Dincludes=<groupId>`，看到 `:compile` 才说明真的进了 classpath。

### L1-10 阿里云镜像上 `okhttp:5.5.1` 的 jar 是**残缺的**（1KB，仅 META-INF），必须锁 4.11.0（W7-P2 实证）

**现象**：pom 里不写版本、走 Spring Boot BOM 托管的 `okhttp:5.5.1`，`dependency:tree` 显示 `:compile`，但编译报「程序包 okhttp3 不存在」。

**排查**：
```powershell
# 直接看 jar 里有没有类文件
Add-Type -AssemblyName System.IO.Compression.FileSystem
$z = [IO.Compression.ZipFile]::OpenRead("<repo>\com\squareup\okhttp3\okhttp\5.5.1\okhttp-5.5.1.jar")
$z.Entries | Where-Object { $_.FullName -match 'OkHttpClient' }   # → 空
# 对比 4.11.0：769KB / 341 个类，有 okhttp3/OkHttpClient.class
```
**5.5.1 的 jar 只有 1KB**，删掉重下也一样（镜像上的文件本身就是坏的）。
**解决**：显式锁 `4.11.0`（本地完整、Java 生态长期稳定版本），并在 pom 注释里写明原因。

**通用排查法**：编译报「找不到某个包」但 `dependency:tree` 显示在 classpath 里 → **先怀疑 jar 是坏的**，用 ZipFile 打开看条目数，比看大小更准。

### L2-32 pg_trgm 的 `%` 操作符用**全局阈值 0.3**，对「短关键词 vs 长段落」几乎永不命中（W7-P2 实证）

**现象**：文档里明明有 `GB50300-2013`，用 `content % 'GB50300'` 却召回不到。

**根因**：`%` 操作符用的是 `pg_trgm.similarity_threshold`（**默认 0.3**）。而 `"GB50300"` 与一个 80 字段落的**三元组相似度只有约 0.05**——短串对长文的 trgm 相似度天然很低。

**这是混合检索的一个隐形陷阱**：关键词通道的职责恰恰是「专有名词/编号精确命中」（向量检索最容易漏的），用全局 0.3 阈值等于把这个通道废掉。

**解法**：改用 `similarity(content, ?) >= ?` **显式传阈值**（默认 0.01 = 至少一个三元组重叠），阈值可通过配置调参：
```sql
SELECT ..., similarity(content, ?) AS sim
FROM bc_ai_chunk WHERE tenant_id = ?
  AND similarity(content, ?) >= 0.01
ORDER BY sim DESC LIMIT ?
```

---
### L2-33 余弦相似度原始范围是 **[-1,1]**，混合检索融合前必须先归一到 [0,1]（W7-P3 实证）

**现象**：引用展示的「相关度」出现 **-0.0217** 这种负数，断言「分数应在 0~1」失败。

**根因**：向量通道返回的是**余弦相似度**（-1 反向、0 正交、1 同向），而关键词通道的
`similarity()` 在 [0,1]。两者直接加权求和，负余弦会把融合分拖成负数。

**三个后果**（都不只是"数字难看"）：
1. **排序错乱**：负分的块排到最后，而它可能比 0 分（正交）的更相关；
2. **拒答误判**：`score < threshold` 对负数必然成立，把「有点相关」的块也拒掉；
3. **展示无意义**：用户看到「相关度 -0.02」无法理解。

**解法**：`sim01 = (cos + 1) / 2` 线性映射到 [0,1]。
**为什么不用 `max(0, cos)` 截断**：截断会让「方向相反」(-1) 与「正交」(0) 都变 0，丢失区分度。

### L2-34 拒答阈值**必须按 embedding 模型的分数分布标定**，不能照搬默认值（W7-P3 实证）

**实测数据**（本项目 mock embedding，归一化后的融合分）：

| 问题 | topScore |
| --- | --- |
| 相关问题「材料进场需要核验什么」 | **0.4571** |
| 无关问题「今天北京天气怎么样」 | **0.3737** |

**只差 0.08**——这是 **mock（字面 n-gram 哈希）的固有缺陷**：任何中文文本之间都有零散字面重叠，
基线相似度都在 0.35 上下，无法像真实语义模型那样把两者拉开到 0.1 vs 0.9 的量级。

**两条结论**：
1. **换 embedding 模型必须重调拒答阈值**——阈值不是超参数里能"抄一个"的东西，由分数分布决定。
   真实模型（千问/OpenAI）的余弦分布与 mock 完全不同，阈值要重新标定；
2. **mock 能验证管道，但不能验证语义判别力**。所以 Phase 5 的 20 条评测**必须**用真实模型跑，
   否则答对率是假的。

**标定方法**（接入真模型后照做）：取 20~30 条「相关问题 + 无关问题」样本，分别算 topScore，
选一个能分开两组的阈值；再把阈值作为实验项记录到 `bc_ai_experiment` 表。

### L3-27 组装上下文的 token 估算**不能重复累加**（W7-P3 实证）

**现象**：预算 6000 token，但组装结果估算出 **12110**，断言失败。

**根因**：`systemPrompt` **本身就包含** `contextBuilder` 的全部内容，
代码里又额外加了一次 `estimateTokens(systemPrompt)` —— 等于把资料算了两遍。

**正解**：估算口径 = 已选内容的 token + user 问题的 token（指令模板的固定开销很小，可忽略）。
**通用教训**：凡是"把 A 拼进 B 再统计 B 的大小"的场景，都要检查有没有把 A 重复计入。

---
### L4-1 评测的**判分逻辑**不能用「措辞模板」去卡自然语言输出（W7-P5 实证）

**现象**：拒答专项首轮 4/5，Q18 被判失败。但模型的真实回答是：
> 「根据您提供的参考资料，其中未包含任何关于编程或算法实现的内容，
>   因此无法依据这些资料回答『如何用 Python 写一个快速排序算法』的问题。」

——这是**完全正确**的拒答，只是措辞不在白名单（`无法回答`/`没有找到`）里。

**根因**：判分用了固定措辞匹配，而 LLM 的表达方式几乎无穷。

**修复**：改为**多组关键词任一命中**：
```java
saysCannotAnswer   = (含"无法"||"不能") && (含"回答"||"答复"||"给出")
saysNoRelevantInfo = (含"未包含"||"不包含"||"没有"||"未涉及") && (含"资料"||"参考"||"文档")
saysOutOfScope     = 含"不在" && 含"范围"
```
并补单元测试把真实遇到的句子锁成回归用例。

**为什么这个坑特别值得记**：**判分逻辑是评测的裁判**。裁判判错，整个评测数据就不可信——
要么把合格拒答判成幻觉（让人去调一个没问题的参数，白烧 token），
要么把真幻觉放过（编造的规范条文上线）。它的重要性不亚于被测代码本身。

**通用做法**：任何「用规则判断自然语言输出」的地方（评测判分、意图识别、内容审核），
都要用**语义组合条件**而不是**字面白名单**，并为真实遇到的表达补回归用例。

### L4-2 小知识库上的 100% 答对率**不能代表真实效果**（W7-P5 诚实记录）

**实测**：20 题评测 **20/20 = 100%**（远超 spec 要求的 80%）。

**但这个 100% 的诚实解读**：
- 知识库只有 **4 个 chunk / 753 字**，而真实企业知识库是几百份文档、上万 chunk；
- 题目围绕文档原文设计，真实用户问法更发散、更口语化；
- 未测长文档（753 字远小于真实规范），分块边界问题在长文档上才明显。

**结论**：它证明「管道正确、模型可用、拒答有效」，**不能证明「真实企业知识库上的效果」**。
对外表述时（README/简历）必须说清测试条件，不能说「RAG 答对率 100%」——那是误导。
（这也是 R-6 的精神：数字要带环境与条件才有意义。）

---
### L3-28 `BaseMockitoUnitTest` 是**严格桩**模式，多余的 `when()` 会报 `UnnecessaryStubbingException`（W7-P4 实证）

**现象**：给 `ObjectProvider.getIfAvailable()` 打了桩，测试类里 7 个用例有 1 个（`testNoServiceAvailable`）自己造了个空 provider 不用这个桩 → 整个类报错，**不是那个用例失败，是所有用例一起红**。

**修复**：对「部分用例不用」的桩用 `lenient()`：
```java
lenient().when(provider.getIfAvailable()).thenReturn(mockService);
```
**更好的做法**：**不加没用到的桩**。本类一开始还桩了 `mockService.modelName()`，其实故障切换状态机根本不调它 → 删掉即可。

**教训**：严格桩是好事（逼你别写没用的测试代码），但它的报错信息指向 `setUp` 行号、而不是真正没用到它的那个用例，容易误判成"mock 用错了"。

### L2-35 `ValueOperations` 接口方法太多，手写替身必然漏方法；用 Mockito `doAnswer` 更省事（W7-P4 实证）

**现象**：为了测 `TokenUsageService`（依赖 `StringRedisTemplate.opsForValue()`），手写一个内存实现 → 编译报"必须覆盖或被声明为抽象"十几处。

**根因**：`ValueOperations<K,V>` 有几十个方法（`set/get/increment/multiGet/setIfAbsent/...`），
手写实现既冗长又容易漏。而且大部分方法与当前测试无关。

**正解**：用 Mockito 只实现**用到的两个方法**，并保持 Redis 的真实语义：
```java
when(valueOps.increment(anyString(), anyLong()))
    .thenAnswer(inv -> store.computeIfAbsent(key, k -> new AtomicLong(0))
                              .addAndGet(delta));   // 模拟 INCR 的累加语义
when(valueOps.get(anyString()))
    .thenAnswer(inv -> { AtomicLong v = store.get(key); return v == null ? null : String.valueOf(v.get()); });
```
**通用原则**：给「方法巨多的框架接口」造替身，用 mock 框架的 `Answer` 而非手写实现类。

---
### L2-36 PDF 的表格结构在「纯文本抽取」中**必然丢失**，靠多空格启发式识别不可靠（W8-P9 实证）

**实测数据**（两组，都识别出 **0 个**表格）：

| 文档 | PDFBox 质量 | 表格识别 |
| --- | --- | --- |
| GB50204（字体损坏） | GARBLED | 0 |
| **generated-tables（编码正常、4 个线条表格）** | **GOOD（乱码率 0%）** | **0** |
| 同文档用 MinerU | GOOD | **4/4** ✅ |

**根因**：PDF 里**没有「表格」这个概念**——只有「在某个坐标画了这些字」。表格是人类的视觉解读。
纯文本抽取得到的是**扁平字符流**，列与列的边界信息完全丢失。

**所以「用多空格判断列分隔」这个启发式基本无效**：
- PDFBox 的 `setSortByPosition(true)` 会按坐标排序，但**不会插入列分隔符**；
- 表格单元格的文字往往被压成独立短行（每行一个单元格），最长连续「表格行」可能只有 1；
- 实测中真正触发降级的是「**短行占比 88%**」，而不是「连续表格行」。

**正解**：表格识别必须用**版面分析模型**（MinerU 这类，做视觉检测），且依赖两个条件：
1. **文字层正确**（字体编码没坏）
2. **视觉分析可用**（模型能看到线条边界）

缺一不可——GB50204 文字坏了，MinerU 也识别不出表格。

**工程实现**：`PdfContentAnalyzer` 用三个软指标判「是否值得付 MinerU 代价」：
表格连续行 ≥3 / 短行占比 ≥45% / 数字行占比 ≥20%。**短行占比是最灵敏的**。

### L1-11 MinerU 4.x 集成的四个必踩坑（W8-P9 实证）

| 坑 | 现象 | 解法 |
| --- | --- | --- |
| **CLI 变了** | `mineru -p <file>` → `No such option: -p` | 用 **`mineru-kit parse <path> --tier flash -f markdown`** |
| **需先启服务** | `mineru parse` → 「本地 mineru 服务未运行」 | 改用 **`mineru-kit`**（无状态转换，不需要服务） |
| **数据目录被拒** | `[WinError 5] 拒绝访问: C:\Users\XX\.mineru` | 设 **`MINERU_HOME`** 指向可写目录 |
| **HF 缓存被拒** | `I/O error ... 拒绝访问` | 设 **`HF_HOME`** + `HUGGINGFACE_HUB_CACHE` |

**性能实测**（RTX 4060 GPU，flash 档）：
- 79 页 → **136 秒**（约 0.58 页/秒）
- 2 页 → **4.5 秒**
- 对比 PDFBox：79 页 **2.4 秒**（**快 57 倍**）

**结论**：MinerU 只能放在**异步管道**里，不能用于在线请求。

### L1-12 PDFBox 生成中文 PDF 的两个字体坑（W8-P9 实证）

**① `.ttc` 不能直接加载**

```java
PDType0Font.load(doc, new File("C:/Windows/Fonts/msyh.ttc"))
// → IOException: 'head' table is mandatory
```

**原因**：`.ttc` 是 TrueType **Collection**（一个文件含多个字体），按单字体格式解析找不到 head 表。
**解法**：用 `.ttf`（`simhei.ttf`、`Deng.ttf` 都是单字体）。加载 `.ttc` 需要 `TrueTypeCollection` 按索引取子字体。

**② 中文字体缺部分符号字形**

```java
cs.showText("100m³")
// → IllegalArgumentException: No glyph for U+00B3 (³) in font SimHei
```

**解法**：绘制前 `sanitize()` 替换为 ASCII 等价物：
`³→3`、`²→2`、`≤→<=`、`≥→>=`、`±→+/-`、`℃→C`、`—→-`

**关键**：**测量宽度（`getStringWidth`）也要用同一个过滤后的字符串**，否则会出现「量出来没超但画出来溢出」。

---
### L3-29 **绝不用 PowerShell 正则批量改 Java 源码**——拼接语法错误会静默把文件写成空（W8 实证）

**事故经过**：为给 6 个测试类批量补构造器参数，写了：

```powershell
$c2 = $c -replace '(new DocumentVectorizeService\(...\))', '$1,' + "`r`n" + '  new PdfParseDispatcher(...)'
```

PowerShell 报 `-ireplace 运算符只允许后面包含 2 个元素，而不是 12 个元素`（因为 `+` 拼接优先级问题，
整个表达式被当成 replace 的第 3~12 个参数）。**但错误信息没有阻止写入**——
后续 `[IO.File]::WriteAllText($p, $c2, ...)` 里 `$c2` 为 `$null`，**把 6 个文件全写成空**。

**更糟的是**：Maven 编译**居然通过了**（`compile-exit=0`），因为 surefire 发现没有测试类就当成功——
**空文件不会报编译错，只会让测试消失**。

**恢复**：`git checkout HEAD -- <6 个文件路径>` 全部还原（行数 204/186/217/252/257/199 都对）。

**纪律（下次必须遵守）**：
1. **批量改代码用 `edit` 工具逐个改**，不用 PowerShell 正则；
2. 如果非要用脚本，**先 `WriteAllText` 到 `.bak`，再用 `if ($c2 -and $c2.Length -gt 0)` 守卫**；
3. **改完必须验证**：`(Get-Content $f | Measure-Object).Count -gt 0`，而不是只看编译结果；
4. **警惕「编译过了但测试消失了」**——对比测试总数（本次 122 → 应 127，若还是 122 就该怀疑）。

**同类风险**：任何「用脚本批量生成/修改源码」的自动化（代码生成器、批量重命名、批量加注解），
都必须有「产物非空 + 行数合理」的断言。

---
## 四、待验证 / 已知未闭环

| # | 事项 | 状态 | 计划 |
| --- | --- | --- | --- |
| 1 | `bpm_category`/`bpm_form`/`bpm_user_group` 为空，流程分类下拉为空 | 未闭环 | W3 补数据 |
| 2 | BPM SQL 的星球授权与公开仓库合规 | 待决策 | W3 前评估（或自行还原 DDL） |
| 3 | Nacos 是否改回 `dev` 命名空间 | 临时方案 | W2 后评估（ADR-002 升级） |
| 4 | 前端仍为 `yudao-demo` 预编译版（含无关菜单） | 临时 | W3 起换 `yudao-ui-admin-vue3` 源码裁剪 |
| 5 | `/actuator/health` 是否统一补齐 actuator | 已绕过 | 视需要（当前用 TCP 探测） |
| 6 | 启动脚本仍在仓库外（`D:\project\tmp\start-all.ps1`） | 已入库 `scripts/start-base.ps1` | 已完成 |
| 7 | `_tmp_outline.json`、`_tmp_txt/` 两个未跟踪杂项 | 未处理 | 待用户确认删除或忽略 |
| 8 | **本地 RocketMQ broker 的事务消息链路异常**（W6-P5 实证）：`RocketMQTemplate#sendMessageInTransaction` 返回 `SEND_OK` + `localTxState=COMMIT_MESSAGE`，但目标 topic 的 broker offset **不增长**、`RMQ_SYS_TRANS_HALF_TOPIC` 持续累积（InTPS > 0）、按 msgId 查不到消息、`RMQ_SYS_TRANS_CHECK=NO`；`mqadmin updateBrokerConfig` 返回 "success" 但 `getBrokerConfig` 读不到新值。导致 `RequisitionDeductMqE2EIntegrationTest`（真 MQ + 真库）跑不通 | **未闭环**（判定为中间件环境问题，非业务代码：同环境 `RequisitionTimeoutDelayLevelIntegrationTest` 的**普通延时消息**能正常收发） | 排查方向：① broker 版本 5.3.1 的 standalone `broker.conf` 是否缺事务消息相关配置（`transactionCheckMax/transactionTimeOut` 之外还有 `transactionCheck` 服务的启动条件）；② `updateBrokerConfig` 未生效说明 Namesrv/Broker 的配置同步链路有问题，考虑**重启容器**而非热更新；③ 若确认 broker 侧不可修复，改为在本集成测试里用**普通消息**（`syncSend`）覆盖"消费 → 扣减 → 流水 → 状态"最小闭环，事务消息语义单独由 `RequisitionDeductTransactionListenerTest`（已有 13 例）覆盖，并在汇报中声明口径差异 |

---

## 五、追加约定

- 新增条目用 `L{类别}-{序号}`，类别：1=环境、2=基座、3=流程；
- 每条必须包含：**现象**（可观测）/ **原因**（根因）/ **修复**（可执行）/ **影响面**（谁要遵守）；
- 只有**实际踩到并验证修复**的才写进来，不写「可能存在的理论风险」；
- 失效条目保留并标记 `【已失效：原因】`，不删除。

### L3-24 「造数/断言脚本自己算出来的数字」也要过断言：`$out` 变量与 `$Out` 参数撞名会静默改掉输出路径（W6-P5 实证）

**现象**：压测断言脚本 `assert-perf.ps1` 明明打印了 `[assert] 结果已写入 D:\project\buildcloud\scripts\perf\results\assert-v2-300.json`，但目标文件始终不出现，反而在仓库根目录多出一个**名叫 `996610` 的文件**（内容是断言 JSON）。

**根因**：脚本里有一段 `$out = Invoke-Redis ...`，而参数是 `[string]$Out`。**PowerShell 变量名大小写不敏感**，`$out` 与 `$Out` 是同一个变量——于是取 Redis 值的动作把「输出路径」覆盖成了 Redis 里的库存数字，写文件时就写到了当前目录下一个叫 `996610` 的文件里。同一条纪律还适用于 `$out` / `$OUT` / `$Out` 这类通用名做局部变量。

**修复**：局部变量一律避开参数名（本例改为 `$redisOut` / `$sqlOut` / `$dockerOut`）；并且「写文件」的实现要**先显式解析目录**：

```powershell
$outDir = if ($outDirRaw) { $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($outDirRaw) }
          else { (Get-Location).Path }
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$outFull = Join-Path $outDir (Split-Path -Leaf $Out)
```

（`GetUnresolvedProviderPathFromPSPath` 对「父目录不存在」的相对路径会把整串当文件名，这是上面那串现象的另一半原因。）

**影响面**：所有「参数名 + 局部变量」共存的 PowerShell 脚本（造数、断言、巡检）。**自检办法**：脚本跑完立刻 `Get-ChildItem . -Filter *.json` 看根目录有没有陌生数字文件名。

### L1-8 PowerShell 5.1 的五个「参数/数组/编码」坑（W6-P5 一次性踩全，可当清单用）

**背景**：W6-P5 写压测脚本时，`seed-perf.ps1` 与 `run-harness.ps1` 在首个"能跑"之前连续挂了 6 次，全部是 PowerShell 本身的语义问题，**没有一个是业务问题**。下面每一条都给「现象 → 根因 → 正解」，按踩到的顺序排列。

| # | 现象（原样报错） | 根因 | 正解 |
| --- | --- | --- | --- |
| 1 | `Unexpected token '鏈帹鍒?'` / 中文字符串被拆成两半的语法错误 | 文件存成 **UTF-8 无 BOM**，Windows PowerShell 5.1 按 **ANSI** 解码，中文的多字节被拼出引号 | `.ps1` **必须 UTF-8 带 BOM**（`[IO.File]::WriteAllText($p, $s, (New-Object Text.UTF8Encoding($true)))`）。`read`/`write` 工具不会自动加 BOM，写完要补一次 |
| 2 | `A positional parameter cannot be found that accepts argument '+'`，报错行指在 `param(` 块 | 把变量命名成 **`$Java` / `$Jar` / `$Host`**（内置或引擎变量），在 UTF8NoBOM 配置的 runspace 里参数绑定阶段就炸 | 变量加前缀（`$javaExe` / `$jarExe`），别用通用英文名 |
| 3 | `docker.exe: No such container: Bccqwbvy2eh0lixjg745t3` | 用 `$bytes \| & docker exec -i ...` **往原生命令 stdin 写字节**，5.1 的管道把它拼进了命令行 | 别试图修管道：把内容写临时文件，用 `cmd /c "... < ""$tmp"" "` 重定向；密码走 `docker exec -e MYSQL_PWD=xxx`（不进命令行） |
| 4 | `Table 'ruoyi-vue-pro.$shardFullName' doesn't exist`（**变量名原样出现在 SQL 里**） | 用 `@"..."@`（here-string）拼含反引号的 SQL——here-string 里 **反引号不是转义符**，`` `$var` `` 原样输出 | 含 SQL 标识符反引号的字符串用**普通双引号**：`"DELETE FROM ``$db``.``$tbl`` ..."`（`` `` `` 才是转义反引号） |
| 5 | `[math]::Floor($id / 4) % 8` 拼进表名变成 `bc_stock_log_0.0` | PowerShell 的 `/` 对两个**整数**也做**浮点除法**，`Floor` 返回 double | 整数商用 `[long]([math]::Truncate([double]$id / 4.0))`；或全程用 `[math]::DivRem` 的 `Quotient`（注意参数类型要匹配） |
| 6 | `ERR wrong number of arguments for 'get' command` | ① `Invoke-Redis @('DEL', 'a' + $x + 'b', 'c')`：**逗号优先级高于 `+`**，数组被拆成多个参数；② 参数里混进 `null` 会被传成空参数 | 调用点**先把字符串拼进变量**再传数组：`$k = 'pm:stock:' + $p + ':' + $m; Invoke-Redis @('GET', $k)`；被调函数里 `@($args | Where-Object { $_ -ne $null -and "$_" -ne '' })` 过滤空值 |

**通用教训**：PowerShell 脚本的失败点几乎都在「字符串拼接 / 变量命名 / 外部程序传参 / 文件编码」这四件事上，**跟业务逻辑无关**。写这类脚本时不要一次写 200 行再跑——每加 20 行跑一次，报错才定位得快。另外：`set X=...&& mvn` 这类 `cmd` 拼串对含特殊字符的密码依然脆弱（L3-16 已述），密码用 `-e`/环境变量目录传，不要进命令行。

**影响面**：所有 `scripts/*.ps1`（造数、压测、巡检、运维）。 
