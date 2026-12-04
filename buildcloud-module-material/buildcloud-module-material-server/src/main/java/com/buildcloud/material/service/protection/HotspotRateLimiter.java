package com.buildcloud.material.service.protection;

import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static com.buildcloud.material.enums.ErrorCodeConstants.MATERIAL_RATE_LIMITED;

/**
 * 热点参数（materialId）限流器 —— 应用层轻量实现（spec v1.2 §6.1 步骤①）
 *
 * ========== 为什么不引 Sentinel（**这是与 spec 的差异，务必读完**） ==========
 *
 * spec §6.1 步骤① 的原文是「网关 Sentinel 限流（接口级 + 热点参数 materialId）」。
 * 落地时核实：**基座（yudao-cloud master-jdk17）未内置 Sentinel**——全仓 pom 无任何
 * `sentinel` 坐标（W1 读码已发现，W5-P5 再次确认）。
 *
 * 按 AGENTS §6.4「不主动新增依赖 / 优先用现有能力」，本 Phase 用**三层等价实现**：
 *
 * | spec 的 Sentinel 能力 | 本 Phase 的实现 | 位置 |
 * | --- | --- | --- |
 * | 接口级流控（QPS） | 基座 {@code @RateLimiter}（Redisson RRateLimiter 令牌桶） | Controller 注解 |
 * | 热点参数流控（按 materialId） | **本类**：Redis + Lua 固定窗口 | 本类 |
 * | 限流的友好响应 | 复用基座 TOO_MANY_REQUESTS / 本模块 1-102-100-000 | {@link #tryAcquire} |
 *
 * **差异如实记录**：Sentinel 额外提供熔断降级、热点参数规则的**控制台可视化配置与 Nacos 持久化**、
 * 簇点链路监控——这些当前**没有**。生产口径应上 Sentinel
 * （`sentinel-spring-webmvc-v6x-adapter` + Nacos datasource），当前方案是
 * 「在基座能力范围内的等价实现」。
 *
 * ========== 与 Sentinel 熔断的顺序关系（plan-sp-resilience Phase 2 补记，ADR-008 §决策 7） ==========
 *
 * 请求判定顺序固定为：**网关限流（Phase 1 Sentinel GatewayFlowRule）→ 基座 @RateLimiter
 * （按调用方）→ 本类热点限流（按 materialId）→ Sentinel 熔断（DegradeRule）→ 业务**。
 * 即「**限流在前、熔断在后**」：限流是主动拒绝超量流量（成本最低，且拒绝的是"本来也会
 * 被打挂的请求"），熔断是下游已劣化后的止损（代价是丢弃**能正常服务**的请求，所以必须
 * 最后触发）。落到代码位置：熔断的 {@code @SentinelResource} 加在
 * {@code RequisitionServiceImpl#submitRequisition} 方法上（AOP 最外层），本类的
 * {@code acquireOrThrow} 在方法体**内部**执行——因此熔断打开时请求在进入方法体之前
 * 就被 fallback 短路，根本到不了本类；熔断关闭时两层各自独立生效，互不替代：
 * 本类管「正常系统下单一物料被集中打」，熔断管「Redis/DB 系统性劣化后的整体止损」。
 * 本类的行为与逻辑**不变**（只补本段注释，plan-sp-resilience Phase 2 约束）。
 *
 * ========== 为什么热点限流不能只靠基座 @RateLimiter ==========
 *
 * 基座 `@RateLimiter` 的 5 个 Key 解析器（默认/用户/IP/节点/SpEL）都是**按调用方**维度计数。
 * 但热点问题是「**按资源**」的：1000 个不同用户，每人每秒 1 次，接口级限流全部放行，
 * 而 1000 QPS 全打在**同一个 materialId** 的库存行与 Redis key 上。
 * 两者互补：接口级挡"一个人刷"，热点级挡"所有人抢同一个物料"。
 *
 * ========== 实现要点 ==========
 *
 * - **失败方向是"放行"**：Redis 不可用/脚本异常时返回放行（限流是保护层，不能变成可用性单点）；
 * - **配置非法才抛错**：limit/window <= 0 属于**配置错误**（不是运行期抖动），必须显式报错，
 *   否则"限流悄悄失效"会在压测时表现为"限流没起作用"，非常难查；
 * - 触发限流抛 {@code MATERIAL_RATE_LIMITED}（1-102-100-000），**不抛原始异常**，
 *   由基座全局异常处理器转成 {@code CommonResult}；
 * - Lua 脚本与 `scripts/lua/` 下的副本逐字节一致（单测 `MaterialHotspotRateLimitLuaSyncTest` 守护）。
 *
 * @author buildcloud
 */
@Component
@Slf4j
public class HotspotRateLimiter {

    /**
     * 限流脚本 classpath 位置
     */
    static final String SCRIPT_PATH = "lua/material-hotspot-ratelimit.lua";

    /**
     * 热点限流的 Key 前缀：`rl:hotspot:{dimension}:{value}`
     *
     * **不带**时间桶后缀：过期由 Lua 里的 `EXPIRE`（只在 count==1 时设置）负责，
     * key 本身就是一个窗口的计数器（详见 `lua/material-hotspot-ratelimit.lua` 头部）。
     * 前缀里的 `{dimension}` 让同一份实现可以给别的资源复用（如 projectId）。
     */
    static final String KEY_PREFIX = "rl:hotspot:";

    /**
     * 物料维度的 key 前缀：`rl:hotspot:material:{id}`
     */
    static final String MATERIAL_DIMENSION = KEY_PREFIX + "material:";

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private MaterialCacheProperties properties;

    /**
     * 脚本内容（启动时加载一次；几百字节，没必要每次读文件）
     */
    private String script;

    /**
     * 启动探活：脚本内容加载 + 语法正确性（**不访问 Redis**）
     *
     * ========== 为什么启动期不真跑一次脚本（W5-P5 实测修正） ==========
     *
     * 初版在这里 `eval` 了一次做探活，结果单测里拿到的 {@code code=null} 被
     * "启动探活"这条分支吃掉了——`init()` 里的 eval **也**走了 mock/stub 的返回值路径，
     * 直接把探活数字当成"限流计数"。更严重的生产风险是：启动期 Redis 短暂不可用时，
     * 探活失败只会打一条 error，真正的语法错误就被掩盖成"连不上"。
     *
     * 现在：
     * - 启动期只做**本地能判定**的事：脚本能否读到、是否非空、是否含必要关键字（fail fast 于构建产物）；
     * - **语法**由真 Redis 在第一次执行时校验（Redis 会返回 `ERR Error compiling script`），
     *   由 {@link #tryAcquire} 的降级分支记 error 日志——那时日志里能看到真实的 Redis 报错文本。
     */
    @PostConstruct
    public void init() {
        this.script = readScript();
        if (script.isBlank()) {
            throw new IllegalStateException("热点限流 Lua 脚本为空：" + SCRIPT_PATH);
        }
        if (!script.contains("redis.call('INCR'")) {
            throw new IllegalStateException("热点限流 Lua 脚本缺少 INCR：可能被误替换，路径=" + SCRIPT_PATH);
        }
        log.info("[init][热点限流脚本加载成功（{} 字节）；语法与连通性由首次执行时由 Redis 校验]",
                script.getBytes(StandardCharsets.UTF_8).length);
    }

    /**
     * 尝试获取 1 个热点配额
     *
     * @param materialId 物料编号（null 不限流：参数缺失应在校验层报错，不是这里）
     * @return true = 放行；false = 被限流
     */
    public boolean tryAcquire(Long materialId) {
        if (materialId == null || !properties.getHotspotRateLimit().isEnabled()) {
            return true;
        }
        int count = properties.getHotspotRateLimit().getCount();
        int windowSeconds = properties.getHotspotRateLimit().getWindowSeconds();
        if (count <= 0 || windowSeconds <= 0) {
            // 配置错误：显式报错（静默放行等于关闭限流却没人知道）
            log.error("[tryAcquire][热点限流配置非法 count={} windowSeconds={}]", count, windowSeconds);
            throw new IllegalStateException("热点限流配置非法：count 与 windowSeconds 必须大于 0");
        }
        Long code;
        try {
            code = getScript().eval(RScript.Mode.READ_WRITE, script, RScript.ReturnType.LONG,
                    Collections.singletonList(materialKey(materialId)),
                    String.valueOf(count), String.valueOf(windowSeconds));
        } catch (Exception e) {
            // Redis 不可用：**放行**（限流是保护层，不能成为可用性单点）
            log.error("[tryAcquire][热点限流脚本执行失败，降级放行 materialId={}]", materialId, e);
            return true;
        }
        if (code == null || code == -2L) {
            log.error("[tryAcquire][热点限流脚本返回未识别/参数非法 code={} materialId={}]", code, materialId);
            throw new IllegalStateException("热点限流脚本返回了未识别的返回码：" + code);
        }
        boolean acquired = code >= 1L;
        if (!acquired && properties.getHotspotRateLimit().isLogReject()) {
            log.info("[tryAcquire][热点参数限流触发 materialId={} 窗口内已超过上限（上限 {} 次/{}s，脚本返回 {}）]",
                    materialId, count, windowSeconds, code);
        }
        return acquired;
    }

    /**
     * 尝试获取 1 个热点配额，被限流时**抛业务错误码**（供 Service 直接调用，不抛原始异常）
     *
     * @param materialId 物料编号
     */
    public void acquireOrThrow(Long materialId) {
        if (!tryAcquire(materialId)) {
            throw exception(MATERIAL_RATE_LIMITED, materialId,
                    properties.getHotspotRateLimit().getWindowSeconds(),
                    properties.getHotspotRateLimit().getCount());
        }
    }

    /**
     * 物料维度 key：`rl:hotspot:material:{id}`
     *
     * @param materialId 物料编号
     * @return Redis key
     */
    public static String materialKey(Long materialId) {
        return MATERIAL_DIMENSION + materialId;
    }

    /**
     * 脚本执行器（显式 StringCodec，理由同 `StockPredeductServiceImpl`：默认 JSON codec 会把
     * KEYS/ARGV 序列化成带引号的 JSON，与 redis-cli 侧的 key 对不上，排查时"明明有键却查不到"）
     */
    private RScript getScript() {
        return redissonClient.getScript((Codec) StringCodec.INSTANCE);
    }

    private String readScript() {
        try {
            ClassPathResource resource = new ClassPathResource(SCRIPT_PATH);
            byte[] bytes = resource.getInputStream().readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            // 脚本缺失 = 构建产物不完整，必须启动失败（否则限流"看起来在跑"其实没脚本）
            throw new UncheckedIOException("读取热点限流 Lua 脚本失败：" + SCRIPT_PATH, e);
        }
    }

    /**
     * 供单测断言脚本内容（避免测试类自己读文件两次）
     *
     * @return 脚本文本
     */
    String scriptContent() {
        return script;
    }

}
