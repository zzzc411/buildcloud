package com.buildcloud.material.enums;

import cn.iocoder.yudao.framework.common.exception.ErrorCode;

/**
 * Material 材料域错误码枚举类
 *
 * material 模块使用 1-102-000-000 段（spec v1.2 §7.2 段位分配；AGENTS §4 错误码独立段位）；
 * 同仓对照：project 1-100-xxx / contract 1-101-xxx / report 1-103-xxx / ai 1-104-xxx。
 *
 * 段位内编号约定（按实体分组，与材料域 7 张表一一对应，便于 DAO/Service 对照阅读）：
 * - 010 段：材料目录（bc_material_category）；
 * - 020 段：物料（bc_material）；
 * - 030 段：供应商（bc_supplier）；
 * - 040 段：库存（bc_material_stock）；
 * - 050 段：申领单与明细（bc_requisition / bc_requisition_item）；
 * - 060 段：库存流水（bc_stock_log）；
 * - 070 段：V1/V2 申领链路开关（spec §6.1「同一接口两实现」，W5 起扩展）。
 *
 * 命名约定与 project 模块一致：`{实体}_NOT_EXISTS` 表示按主键/唯一键查不到；
 * `{实体}_{字段}_DUPLICATE` 表示唯一性冲突（由 Service 层查重或唯一索引捕获后转换）。
 *
 * @author buildcloud
 */
public interface ErrorCodeConstants {

    // ========== 材料目录 1-102-010-000 ==========
    ErrorCode MATERIAL_CATEGORY_NOT_EXISTS = new ErrorCode(1_102_010_000, "材料目录不存在");
    ErrorCode MATERIAL_CATEGORY_NAME_DUPLICATE = new ErrorCode(1_102_010_001, "同级下已存在同名材料目录");
    /**
     * 目录下仍有子目录，拒绝删除
     *
     * 树形结构必须保证「先叶子后父节点」，否则子目录的 parent_id 会指向已被删除的节点，
     * 整棵树在加载时出现挂不上的孤儿节点（前端树组件直接丢节点，且难以排查）。
     */
    ErrorCode MATERIAL_CATEGORY_HAS_CHILDREN = new ErrorCode(1_102_010_002, "该材料目录下存在子目录，无法删除");

    // ========== 物料 1-102-020-000 ==========
    ErrorCode MATERIAL_NOT_EXISTS = new ErrorCode(1_102_020_000, "物料不存在");
    ErrorCode MATERIAL_NO_DUPLICATE = new ErrorCode(1_102_020_001, "物料编码已存在");

    // ========== 供应商 1-102-030-000 ==========
    ErrorCode SUPPLIER_NOT_EXISTS = new ErrorCode(1_102_030_000, "供应商不存在");
    ErrorCode SUPPLIER_NO_DUPLICATE = new ErrorCode(1_102_030_001, "供应商编码已存在");

    // ========== 库存 1-102-040-000 ==========
    ErrorCode STOCK_NOT_EXISTS = new ErrorCode(1_102_040_000, "该项目的物料库存记录不存在");
    /**
     * 可用库存不足，拒绝扣减
     *
     * V1 链路在 `SELECT ... FOR UPDATE` 锁行后由 Service 校验抛出；
     * V2 链路则由 Redis Lua 预扣失败或 DB 乐观锁条件更新影响行数 0 时抛出
     * （spec §6.1「防超卖三道防线」的第二道，最后一道是对账 Job）。
     * 提示语带上可用量与需求量，便于前端直接给出「库存不足」的量化说明。
     */
    ErrorCode STOCK_NOT_ENOUGH = new ErrorCode(1_102_040_001, "库存不足（可用 {}，需要 {}）");
    /**
     * 入库数量非法（必须 > 0）
     *
     * 入库只走正向增量（biz_type=1，quantity 记正数）；减少库存必须走申领扣减(2)/退回(3)/冲正(4)，
     * 各自由对应业务链路写入并留痕。若允许「负数入库」，则同一笔业务既可能是入库也可能是出库，
     * 流水的 biz_type 就失去意义，对账时也无法按类型分组核对（spec §5.2 流水口径）。
     */
    ErrorCode STOCK_INBOUND_QUANTITY_INVALID = new ErrorCode(1_102_040_002, "入库数量必须大于 0（当前 {}）");
    /**
     * 库存乐观锁冲突重试耗尽
     *
     * 入库用 `UPDATE ... WHERE id = ? AND version = ?` 条件更新，影响行数 0 表示该行在
     * 「读版本 → 条件更新」之间被其它事务改过（version 已前进）。有限次重试后仍冲突说明热点极端
     * （同一项目同一物料被高频并发写入），此时快速失败比无限重试更安全——避免请求线程被拖死、
     * 连接池被耗尽。提示语带上重试次数，便于压测时定位热点。
     */
    ErrorCode STOCK_UPDATE_CONFLICT = new ErrorCode(1_102_040_003, "库存更新冲突，已重试 {} 次仍失败，请稍后重试");

    // ========== 申领单 1-102-050-000 ==========
    ErrorCode REQUISITION_NOT_EXISTS = new ErrorCode(1_102_050_000, "材料申领单不存在");
    ErrorCode REQUISITION_NO_DUPLICATE = new ErrorCode(1_102_050_001, "申领单号已存在");
    /**
     * 申领单状态流转不正确
     *
     * spec §5.2 状态机：草稿0 → 已提交1 → 已扣减2 → 已出库3 → 已完成4，旁路 部分回退5 / 已关闭8 / 已取消9。
     * 与 project 的 `PROJECT_STATUS_TRANSITION_INVALID` 同构：提示语带上源状态与目标状态，
     * 便于前端在按钮误点（如对已完成单据点驳回）时给出可读原因。
     */
    ErrorCode REQUISITION_STATUS_INVALID = new ErrorCode(1_102_050_002, "申领单状态不允许从【{}】流转到【{}】");
    /**
     * 申领明细为空
     *
     * 一张申领单至少要有一行物料：允许空明细会出现「状态已提交/已扣减但库存一分未动」的空单据，
     * 既污染申领量统计，也让「已扣减」这个状态失去含义（对账时无法解释）。
     */
    ErrorCode REQUISITION_ITEM_EMPTY = new ErrorCode(1_102_050_003, "申领明细不能为空，请至少添加一行物料");
    /**
     * 申领明细中的物料重复
     *
     * 同一物料在明细里出现两行时，V1 的逐行加锁扣减会**对同一行库存行两次加锁**——
     * MySQL 下同一事务内第二次 `SELECT ... FOR UPDATE` 是重入的（不报错、直接读到本事务已改的值），
     * 所以不会死锁，却会让「校验可用量」的语义变得不明显：两行各校验一次 50，
     * 而实际只需要 100，任一时刻只有第一行校验时库存充足。合并成一行扣减才是唯一清晰的语义。
     */
    ErrorCode REQUISITION_ITEM_MATERIAL_DUPLICATE = new ErrorCode(1_102_050_004, "申领明细中物料【{}】重复，请合并为一行");
    /**
     * 申领单当前状态不允许取消
     *
     * 与 {@link #REQUISITION_STATUS_INVALID} 分开的理由：取消的业务前置是「动过库存的两个状态」，
     * 前端需要对「已完成/已取消」给出「单据已结束，无需取消」这类明确提示，而不是笼统的「状态流转非法」。
     */
    ErrorCode REQUISITION_CANNOT_CANCEL = new ErrorCode(1_102_050_005, "申领单当前状态【{}】不允许取消");

    // ========== 申领审批 / 出库 / 退料（W4-P5，仍属 050 段：都是申领单的生命周期动作） ==========

    /**
     * 申领单已有审批中的流程实例
     *
     * 与 contract 域的 {@code CONTRACT_APPROVAL_ALREADY_RUNNING} 同构：同一张单并发发起两个流程，
     * 会得到两个待办、两次回调，驳回时甚至可能回补两次库存。提示语带上在途实例号，运维可直接定位。
     */
    ErrorCode REQUISITION_APPROVAL_ALREADY_RUNNING = new ErrorCode(1_102_050_006, "申领单已有审批中的流程（实例 {}），请先处理该流程");

    /**
     * 发起审批失败：bpm 未返回流程实例编号
     *
     * 必须抛错让事务回滚。否则业务表会留下「审批中(1) 但没有流程实例」的死状态：
     * 永远等不到回调、库存却已按 V1 口径扣减，人工也撤销不了（撤销要 state=1 的 CAS，能做但没人知道要做）。
     */
    ErrorCode REQUISITION_APPROVAL_START_FAILED = new ErrorCode(1_102_050_007, "发起申领审批失败：流程引擎未返回流程实例编号");

    /**
     * 当前状态不允许提交审批
     *
     * 只有草稿(0) 可提交审批；草稿以外（已提交/已扣减/已出库/已完成/已取消…）再提交会
     * 造成重复预扣或把终态单拉回流程，必须先取消重建。
     */
    ErrorCode REQUISITION_APPROVAL_STATUS_NOT_ALLOWED = new ErrorCode(1_102_050_008, "申领单当前状态【{}】不允许提交审批（仅草稿可提交）");

    /**
     * 会签审批人列表为空
     *
     * 会签的实例数 = 审批人个数（基座 BpmParallelMultiInstanceBehavior#resolveNrOfInstances），
     * 空列表会让基座补一个 null 审批人并可能「自动通过」——那是这张单在无人审批下被扣库存，
     * 属于必须拦住的账务风险，故显式报错而不是让它跑下去。
     */
    ErrorCode REQUISITION_APPROVERS_EMPTY = new ErrorCode(1_102_050_009, "会签审批人不能为空，请至少指定 1 人");

    /**
     * 当前状态不允许出库
     *
     * 出库（已扣减2 → 已出库3）是**一次性**动作：重复出库会把 actual_out_time 刷成新时间、
     * 让「在途料时长」报表失真，故用状态 CAS 拦住，并给出可读原因。
     */
    ErrorCode REQUISITION_CANNOT_OUTBOUND = new ErrorCode(1_102_050_010, "申领单当前状态【{}】不允许出库（仅已扣减可出库）");

    /**
     * 当前状态不允许退料
     *
     * 退料只发生在「已出库(3) / 部分回退(5)」：库存还没出库时退料等于撤销申领（走 cancel 回补+冲正），
     * 路径不同、流水类型也不同（3-退回 vs 4-冲正），混用会让对账无法按类型分组。
     */
    ErrorCode REQUISITION_CANNOT_RETURN = new ErrorCode(1_102_050_011, "申领单当前状态【{}】不允许退料（仅已出库/部分回退可退料）");

    /**
     * 退料数量超过可退量
     *
     * 可退量 = 明细 quantity - returned_qty（已退累计）。提示语给出物料、可退量与申请量，
     * 前端可直接展示，不需要再查一次详情。
     */
    ErrorCode REQUISITION_RETURN_QUANTITY_EXCEEDED = new ErrorCode(1_102_050_012, "退料数量超过可退量（物料 {}，可退 {}，本次 {}）");

    /**
     * 退料明细中的物料不在该申领单里
     *
     * 不允许「退一张单没领过的料」：那会让库存净增却不挂任何单据，是对账断点的典型来源。
     */
    ErrorCode REQUISITION_RETURN_ITEM_NOT_IN_REQUISITION = new ErrorCode(1_102_050_013, "退料明细中的物料【{}】不在该申领单中");

    /**
     * 退料明细为空
     *
     * 与 {@link #REQUISITION_ITEM_EMPTY} 分开：建单为空是「单据没内容」，
     * 退料为空是「点了退料按钮但没填数量」，前端提示完全不同。
     */
    ErrorCode REQUISITION_RETURN_ITEM_EMPTY = new ErrorCode(1_102_050_014, "退料明细不能为空，请至少填写一行退料数量");

    /**
     * 退料数量必须大于 0
     *
     * 与建单的「申领数量必须大于 0」分开的原因：建单是参数校验（invalidParamException 级别），
     * 而这里是**业务动作**的语义校验——退 0 等于没退，却会写出一条 quantity=0 的流水
     * （biz_type=3），让「退回笔数」与「实际回补量」对不上，对账时凭空多出噪声行。
     * 数量为负更严重：会变成「反向申领」把库存扣掉，必须显式拦住。
     */
    ErrorCode REQUISITION_RETURN_QUANTITY_INVALID = new ErrorCode(1_102_050_015, "退料数量必须大于 0（物料 {}，本次 {}）");

    /**
     * 退料明细中的物料重复
     *
     * 与 {@link #REQUISITION_ITEM_MATERIAL_DUPLICATE}（建单）同构但独立成码：退料是
     * 「按物料的原子条件更新 returned_qty」，同一物料出现两行时两行各自校验可退量，
     * 会同时通过却合计超过可退量（与 V1 扣减重复物料完全同一类缺陷），故必须合并成一行。
     */
    ErrorCode REQUISITION_RETURN_ITEM_DUPLICATE = new ErrorCode(1_102_050_016, "退料明细中物料【{}】重复，请合并为一行");

    /**
     * 会签审批人人数超过上限
     *
     * 会签实例数 = 审批人个数（基座 BpmParallelMultiInstanceBehavior#resolveNrOfInstances），
     * 误传「整个部门」这类大列表会在 Flowable 里创建海量并行任务，审批列表被淹没且永远集不齐。
     * 上限由 {@code RequisitionApprovalSubmitReqVO#MAX_APPROVERS} 定义，两边引用同一常量。
     */
    ErrorCode REQUISITION_APPROVERS_EXCEED = new ErrorCode(1_102_050_017, "会签审批人最多 {} 人（当前 {} 人）");

    // ========== 库存流水 1-102-060-000 ==========
    ErrorCode STOCK_LOG_NOT_EXISTS = new ErrorCode(1_102_060_000, "库存流水不存在");

    // ========== V1/V2 申领链路开关 1-102-070-000 ==========
    /**
     * V2 申领链路尚未实现
     *
     * spec §6.1 定义的 V2（Redis Lua 预扣 + RocketMQ 事务消息 + 异步落库）属 W5 交付；
     * W4 只交付 V1（`SELECT ... FOR UPDATE` 同步扣减，压测对照组）。
     * 开关存在但选了 V2 时必须**明确报未实现**，绝不能静默回退到 V1——
     * 否则 W5 压测时会以为在压 V2、实际压的是 V1，对照组与实验组同时失效。
     */
    ErrorCode REQUISITION_MODE_NOT_IMPLEMENTED = new ErrorCode(1_102_070_000, "申领链路模式【{}】尚未实现（当前仅支持 V1）");

    // ========== V2 Redis 预扣组件 1-102-080-000（W5-P1，spec §6.1 步骤③） ==========
    /**
     * 预扣数量非法（必须 > 0）
     *
     * Redis 预扣的输入只允许正整数：0 是"没扣也没意义"，负数会变成反向加库存。
     * 与入库的 {@link #STOCK_INBOUND_QUANTITY_INVALID} 分开成码：那一个是"入库单填错"，
     * 这一个"预扣请求本身不合法"，前端处置与告警级别都不同。
     */
    ErrorCode STOCK_PREDEDUCT_QTY_INVALID = new ErrorCode(1_102_080_000, "预扣数量必须大于 0（当前 {}）");

    /**
     * Redis 可用量同步失败
     *
     * 发生在入库后同步 Redis（{@code StockPredeductService#initAvailable}）时：
     * 最常见的是 **ACCUMULATE 模式下 key 不存在**（缓存被清 / 首次入库走了错误的模式）。
     * 必须抛错让人看见——静默成功会让 Redis 与 DB 从这一刻起分叉，
     * 后续所有预扣都基于错误基线，直到对账 Job 才发现。
     */
    ErrorCode STOCK_PREDEDUCT_INIT_FAILED = new ErrorCode(1_102_080_001,
            "Redis 可用库存同步失败（项目 {}，物料 {}，模式 {}，脚本返回码 {}）");

    /**
     * 预扣回滚时账目对不上，脚本已拒绝改动
     *
     * 两种触发：① 明细存在但可用量 key 丢了；② 传入数量与明细记录不一致。
     * 语义是"**库存没有还原**"，必须显式暴露：静默当成功会造成"单据已驳回、库存却没还"，
     * 是账面永久少一块且无人知晓的典型事故（与 V1 的 STOCK_NOT_EXISTS 同款风险思路）。
     */
    ErrorCode STOCK_PREDEDUCT_ROLLBACK_CONFLICT = new ErrorCode(1_102_080_002,
            "预扣回滚失败：申领单 {} 的账目与 Redis 不一致（{}），需人工核对");

    /**
     * 预扣时 Redis 可用量未初始化，且从 DB 回填也失败（库存行不存在）
     *
     * V2 的预扣依赖 `pm:stock:{projectId}:{materialId}` 存在（由入库时的
     * {@code StockPredeductService#initAvailable} 建立）。缓存在以下场景会缺：
     * Redis 重启/被清、项目首次申领（历史库存是 V1 时期入库的）、对账 Job 修复过程中。
     *
     * 这时**不能**直接把「未初始化」当「库存不足」返回给用户（用户会误以为没库存去改数量，
     * 而实际原因是我们缓存没准备好）——正确做法是从 DB `available_qty` 回填基线后重试一次。
     * 只有在 DB 里连库存行都没有时（该项目从未入过此物料）才报本错误码，
     * 语义是"业务前置缺失"，与"库存不足"（STOCK_NOT_ENOUGH）、"系统故障"都不同。
     */
    ErrorCode STOCK_PREDEDUCT_BASELINE_MISSING = new ErrorCode(1_102_080_003,
            "库存尚未初始化，无法预扣（项目 {}，物料 {}）：该项目没有该物料的库存记录");

    // ========== V2 事务消息 / 幂等消费 1-102-090-000（W5-P2，spec §6.1 步骤④） ==========
    /**
     * 事务消息发送失败（提交申领的回滚信号）
     *
     * 触发点：half 消息没发到 Broker（Namesrv 不可达/Broker 拒绝），或本地事务回滚。
     * 此时 V2 处理器已经**回滚 Redis 预扣**并把单据退回草稿，用户看到的应是
     * "提交失败，请重试"，而不是"提交成功"。必须显式报错：静默成功会让用户以为单子提交了。
     */
    ErrorCode REQUISITION_SUBMIT_MQ_FAILED = new ErrorCode(1_102_090_000,
            "申领单 {} 提交失败（扣减消息发送异常），库存预扣已回滚，请稍后重试");

    /**
     * DB 兜底防线触发：Redis 预扣成功但 DB 条件扣减影响 0 行
     *
     * 这是「防超卖三道防线」第二道的告警码（spec §6.1）。含义是 **Redis 与 DB 已漂移**：
     * Redis 认为可用量足够，而 DB 的 `available_qty >= qty` 不成立。消费者据此抛错让 MQ 重试，
     * 超过次数进死信，由对账 Job（P4）人工/自动修复。
     *
     * 之所以要有错误码而不只是日志：死信里的消息、对账报表、告警短信都需要一个稳定的机读标识。
     */
    ErrorCode STOCK_DEDUCT_DRIFT_DETECTED = new ErrorCode(1_102_090_001,
            "库存扣减失败：Redis 与 DB 可用量不一致（申领单 {}，项目 {}，物料 {}，数量 {}）");

    // ========== 服务保护：限流 / 缓存 1-102-100-000（W5-P5，spec §6.1 步骤①②、§6.2） ==========
    /**
     * 热点物料维度的限流触发（spec §6.1 步骤①「热点参数 materialId」）
     *
     * 与基座 {@code @RateLimiter} 的 {@code GlobalErrorCodeConstants.TOO_MANY_REQUESTS}
     * （1-006-000-000「请求过于频繁」）分开成码，原因是两者**处置方式不同**：
     * - 全局频繁 = 这个人在刷接口，前端应弹「你操作太快了」并提示稍后重试；
     * - 单物料热点 = 这个物料被很多人同时申领，前端应提示「该物料当前申请较多，排队中」，
     *   并且运维能从错误码分布里直接看出热点物料（而不是只看到一片 429）。
     *
     * 提示语带上物料编号与限流窗口，前端无需再查一次就能给出可读文案。
     */
    ErrorCode MATERIAL_RATE_LIMITED = new ErrorCode(1_102_100_000,
            "该物料（{}）当前访问过于频繁，请稍后重试（{} 秒内最多 {} 次）");

    /**
     * 物料存在性布隆过滤器未就绪（`bf:material` 未初始化 / 正在 rebuild）
     *
     * 语义是「无法快速排除」而不是「物料不存在」：BF 未就绪时**不能**当成不存在直接拒绝
     * （会把真实存在的物料误判成 404），也不应该跳过保护硬打 DB。
     * 本错误码只在「初始化被显式关闭且没有任何已建好的过滤器」时抛出，
     * 属于**部署/配置问题**，应由运维排查，而不是返回给终端用户当业务错误。
     */
    ErrorCode MATERIAL_BLOOM_NOT_READY = new ErrorCode(1_102_100_001,
            "物料布隆过滤器尚未就绪（{}），请检查初始化配置后重建");

    /**
     * 缓存回源/重建失败
     *
     * 两级缓存（Caffeine + Redis）在「Redis 读失败且回源 DB 也失败」时抛出。
     * 不静默返回空：静默空值会被写进一级缓存 60 秒，把一次 Redis 抖动放大成
     * 「物料不存在」的 60 秒错误结论（比抛错难排查得多）。
     */
    ErrorCode MATERIAL_CACHE_LOAD_FAILED = new ErrorCode(1_102_100_002,
            "物料缓存回源失败（物料 {}）");

    // ========== 跨服务分布式事务：出库 + 成本归集 1-102-110-000（W6-P1，spec §6.4 Seata AT） ==========
    /**
     * 申领单没有可出库的明细（明细为空，或所有行数量为 0）
     *
     * 出库是「按明细逐行扣库存 + 回写项目成本」，没有金额可算的申领单不该产生一次全局事务——
     * 全局事务比本地事务重得多（要注册分支、要抢全局锁），空事务只是浪费 TC 资源。
     */
    ErrorCode REQUISITION_OUTBOUND_ITEM_EMPTY = new ErrorCode(1_102_110_000,
            "申领单（{}）没有可出库的明细（明细为空或数量均为 0）");

    /**
     * 项目成本归集 RPC 调用失败
     *
     * 承载的是「**参与方失败**」这一结果：它在全局事务内抛出 → 发起方的本地事务一并回滚
     * → Seata 二阶段把 material 侧已扣的库存与已写的流水按 undo_log 反向补偿。
     * 报文里带上 Feign 返回的业务错误码与消息（如 1-100-040-002 演示失败），
     * 因为**这条异常出现在 material 的日志里**，若不带下游错误信息，排障只能去翻 project 的日志。
     */
    ErrorCode OUTBOUND_COST_ACCUMULATE_FAILED = new ErrorCode(1_102_110_001,
            "项目成本归集失败（项目 {}，金额 {}）：{}");
    /**
     * 项目成本回冲（退料）RPC 调用失败
     *
     * 与 {@link #OUTBOUND_COST_ACCUMULATE_FAILED} 同一事务语义，只是方向相反（退料要把成本减回去）。
     * 分开成两个错误码而不是复用：两者的业务含义与处置动作不同
     * （成本没加上 → 需要补加；成本没减掉 → 需要补减），合并会让告警无法区分。
     */
    ErrorCode REQUISITION_RETURN_COST_FAILED = new ErrorCode(1_102_110_002,
            "项目成本回冲失败（项目 {}，金额 {}）：{}");

    /**
     * Seata 演示接口未启用（默认关闭）
     *
     * 演示接口会把「出库 + 成本归集」这段全局事务链路原样暴露出来（见 SeataDemoController 的安全边界），
     * 因此默认关闭：只有本地显式打开 {@code buildcloud.material.seata-demo.enabled=true} 才可用。
     * 生产配置里不存在这个开关 = 永远不可用（fail-closed）——**不是**"配错就打开"，而是"不配就关闭"。
     */
    ErrorCode SEATA_DEMO_DISABLED = new ErrorCode(1_102_110_003,
            "Seata 演示接口未启用（需显式设置 buildcloud.material.seata-demo.enabled=true，仅限本地）");

    // ========== 服务熔断降级 1-102-130-000（plan-sp-resilience Phase 2，spec §6.1 / ADR-008） ==========
    /**
     * 预扣入口触发 Sentinel 熔断降级，走 fallback 快速失败
     *
     * 触发点：{@code @SentinelResource(value="stock-prededuct")}（RequisitionServiceImpl#submitRequisition
     * 的对外入口，V1/V2 共同路径）。当 Redis 慢调用比例 / 异常比例超过熔断阈值时，
     * 后续请求**不再进业务方法**（不打 Redis、不打 DB），直接由 fallback 返回本错误码。
     *
     * 语义是「**保护层生效**」而不是「业务失败」：提示语引导用户稍后重试，与
     * {@link #MATERIAL_RATE_LIMITED}（限流：单物料热点，前端提示排队）分开成码——
     * 熔断是全链路保护，限流是单资源热点，两者的告警口径与运维处置完全不同。
     * fallback 里**禁止** DB/Redis 操作（plan-sp-resilience Phase 2 验收标准④）。
     */
    ErrorCode STOCK_PREDEDUCT_DEGRADE = new ErrorCode(1_102_130_000,
            "库存服务繁忙，请稍后重试（熔断保护中）");

    /**
     * 库存查询触发 Sentinel 熔断降级，走 fallback 快速失败
     *
     * 触发点：{@code @SentinelResource(value="stock-query")}（StockServiceImpl#getStock，
     * 管理端库存详情入口）。下游（Redis/DB）异常比例超阈值时熔断，
     * 后续查询直接由 fallback 返回本错误码，不再把请求堆积到下游。
     *
     * 与 {@link #STOCK_PREDEDUCT_DEGRADE} 分开成两个码：写路径（预扣）与读路径（查询）
     * 的熔断是两条独立资源，分开后能从错误码分布直接判断是「提交链路被打挂」还是
     * 「查询链路被打挂」，压测报告（plan-sp-resilience Phase 4）按码统计。
     */
    ErrorCode STOCK_QUERY_DEGRADE = new ErrorCode(1_102_130_001,
            "库存查询服务繁忙，请稍后重试（熔断保护中）");

    // ========== 分库分表：bc_stock_log 32 片 1-102-120-000（W6-P2，spec §6.3） ==========
    /**
     * 库存流水查询缺少分片键 project_id
     *
     * spec §6.3：「业务查询天然带 project_id…全局查询走异步聚合**或限制必须带项目条件**」。
     * 本项目选**限制必须带项目条件**（理由见 docs/architecture/design-sharding.md 第 4 节），
     * 所以"不带 project_id 的流水分页查询"不是"慢一点"，而是**拒绝**：
     * 广播 32 片会让单次查询退化成 32 次全表扫 + 归并，还会把分片键设计的意义抹平。
     *
     * 这个错误码给**接口层**（`GET /stock/log/page` 不带 projectId 时返回）。
     * 若发生在 Mapper/算法层（程序员写错 SQL），抛的是 StockLogShardingException（编程错误，
     * 不是业务错误），两者不要混用：前者用户可纠正（补个条件），后者要改代码。
     */
    ErrorCode STOCK_LOG_SHARDING_KEY_REQUIRED = new ErrorCode(1_102_120_000,
            "库存流水查询必须指定所属项目（projectId）：bc_stock_log 按 project_id 分 32 片，缺少分片键会广播全部分片");

}
