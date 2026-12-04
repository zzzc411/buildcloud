package com.buildcloud.material.framework.sentinel;

import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import com.alibaba.csp.sentinel.datasource.ReadableDataSource;
import com.alibaba.csp.sentinel.datasource.nacos.NacosDataSource;
import com.alibaba.csp.sentinel.property.SentinelProperty;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * material 服务侧 Sentinel 熔断降级配置（plan-sp-resilience Phase 2，spec §6.1 / ADR-008）
 *
 * ========== 职责边界 ==========
 *
 * 本类**只注册熔断规则**（{@link DegradeRule}），不注册流控规则：
 * 限流在前、熔断在后（ADR-008 §决策 7）——限流由网关 Sentinel（Phase 1）、
 * 基座 {@code @RateLimiter}、自研 {@code HotspotRateLimiter}（按 materialId 热点）承担，
 * 本类是**最后一道**防线：下游（Redis/DB）慢或挂时快速失败，不把请求堆积到下游。
 *
 * ========== 两套熔断规则与阈值依据（**不是拍脑袋**） ==========
 *
 * 1. **慢调用比例**（{@link RuleConstant#DEGRADE_GRADE_RT}）：
 *    - {@code count=500}（最大 RT，毫秒）：material 的管理端接口是单表 CRUD（无慢 SQL），
 *      W5 压测（docs/testing/ 下报告）正常 P99 < 200ms；500ms 是 P99 的 2.5 倍余量，
 *      与 plan-sp-resilience Phase 2 任务原文（RT&gt;500ms）一致；
 *    - {@code slowRatioThreshold=0.5}（慢调用比例 &gt; 50%）：一半以上请求慢，说明下游系统性劣化，
 *      不是偶发抖动（偶发慢调用不该熔断——熔断的代价是丢弃能正常服务的请求）；
 *    - {@code timeWindow=10}（熔断时长秒）：下游典型故障（Redis 主从切换、Druid 连接池等待
 *      {@code max-wait=60s} 的前段）在 10s 内要么恢复要么已被运维告警定位；10s 太短会反复
 *      打开/半开震荡，太长会把可恢复的抖动放大成持续不可用；
 *    - {@code minRequestAmount=10}：统计窗口内最少 10 个请求才参与熔断统计——
 *      低流量时段 2-3 个请求恰好超时不能代表服务整体状态（Sentinel 官方默认 5，这里取 10
 *      稍保守，与任务原文建议一致）；
 *    - {@code statIntervalMs=60000}（统计时长 60s）：与管理端操作的实际节奏匹配——
 *      申领提交是低频业务动作，60s 窗口比默认 1s 窗口更能平滑评估"比例"。
 * 2. **异常比例**（{@link RuleConstant#DEGRADE_GRADE_EXCEPTION_RATIO}）：
 *    - {@code count=0.5}（异常比例 &gt; 50%）：与慢调用口径对齐——过半请求异常 = 下游故障，
 *      而个别业务校验异常（库存不足、状态非法，走 ServiceException 正常返回给用户）
 *      **不该**触发熔断；Sentinel 按方法抛出的异常计数，业务校验也会计入，50% 比例 +
 *      {@code minRequestAmount=10} 的组合下，正常业务失败（永远少于一半）不会误触发；
 *    - 其余参数同上（timeWindow=10 / minRequestAmount=10 / statIntervalMs=60000）。
 *
 * ========== 开关 ==========
 *
 * {@code buildcloud.sentinel.enabled}（默认 true）。置 false 时整个配置类不装配，
 * Nacos 数据源不创建、规则不注册——但业务方法照常执行（{@code @SentinelResource} 无规则
 * 即直通，等价于不限流不熔断，不会报错）。验收用例：
 * {@code MaterialSentinelConfigTest#testDisabled_noRulesRegistered}。
 *
 * ========== Nacos 规则源（Phase 3 收敛阈值用同一 dataId） ==========
 *
 * dataId {@code buildcloud-sentinel-material-rules}（group {@code DEFAULT_GROUP}）。
 * **降级启动**：Nacos 连不上时 {@link NacosDataSource} 构造器只打 warn 日志
 * （源码已核对：initNacosListener / loadInitialConfig 均 catch + RecordLog.warn，不抛出），
 * 服务照常启动，本地规则（{@link #defaultRules()}）作为兜底已先注册——
 * 这是 fail-open：规则源挂了不放大故障（ADR-008 §影响面「故障模式」）。
 * Nacos 恢复或配置变更后，监听器推送新规则覆盖本地规则（Sentinel 动态规则标准行为）。
 *
 * ========== 与网关侧的关系 ==========
 *
 * 网关（Phase 1）用 WebFlux 的 {@code GatewayFlowRule}，服务侧这里用 Servlet 的
 * {@code DegradeRule} + {@code @SentinelResource}——两侧规则类型不同、dataId 不同
 * （网关 {@code buildcloud-sentinel-rules} / 本服务 {@code buildcloud-sentinel-material-rules}），
 * 见 ADR-008 §决策 4（WebFlux vs Servlet 接入差异）。
 *
 * @author buildcloud
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "buildcloud.sentinel", name = "enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class MaterialSentinelConfig {

    /**
     * 被保护资源 1：预扣入口（{@code @SentinelResource} 在 {@code RequisitionServiceImpl#submitRequisition}）
     *
     * 选这个入口而不是内部私有方法：{@code @SentinelResource} 走 AOP 代理，
     * **自调用（this.xxx）不经过代理**，加在内部方法上静默不生效——这是 Sentinel 注解
     * 接入的经典坑。submitRequisition 是 Controller 直接调用的对外入口（V1/V2 共同路径），
     * 代理必经。
     */
    public static final String RESOURCE_STOCK_PREDEDUCT = "stock-prededuct";

    /**
     * 被保护资源 2：库存查询入口（{@code @SentinelResource} 在 {@code StockServiceImpl#getStock}）
     */
    public static final String RESOURCE_STOCK_QUERY = "stock-query";

    /**
     * 熔断规则在 Nacos 的 dataId（group 固定 DEFAULT_GROUP，与配置中心一致）
     */
    public static final String NACOS_DATA_ID = "buildcloud-sentinel-material-rules";

    /**
     * 规则 JSON 的解析器：Nacos 推送的 JSON 数组 → {@code List<DegradeRule>}
     *
     * 用基座 {@link JsonUtils} 而不是 fastjson：material-server 的 classpath 里基座
     * Jackson（yudao-common）是必有的，fastjson 是可选坐标（BOM 托管但模块未声明），
     * 不为解析器引入额外依赖。规则 JSON 字段名与 {@link DegradeRule} 的 setter 一致
     * （grade/count/timeWindow/…），官方控制台推送格式即此。
     */
    static final com.alibaba.csp.sentinel.datasource.Converter<String, List<DegradeRule>> RULE_PARSER =
            source -> {
                if (source == null || source.isBlank()) {
                    // Nacos 上还没建配置 / 配置被清空：**不能返回空规则**——
                    // Sentinel 的 updateValue(empty) 会把规则整体清掉，等于熔断保护被静默拆除
                    // （NacosDataSource.receiveConfigInfo / loadInitialConfig 都会把 null/空串喂给
                    // parser，源码已核对）。这里回退到本地兜底规则，保证"任何时刻至少有兜底熔断"。
                    return defaultRules();
                }
                return JsonUtils.parseArray(source, DegradeRule.class);
            };

    @Value("${NACOS_SERVER_ADDR:127.0.0.1:8848}")
    private String nacosServerAddr;

    /**
     * 注册 Nacos 动态规则源（先注册本地兜底规则，再让 Nacos 覆盖）
     *
     * <p>顺序说明：{@link #afterPropertiesLoad()} 已在启动时注册本地规则兜底；
     * Nacos 数据源构造时若推送了配置，会覆盖同资源同类型的规则（Sentinel 规则管理语义）。
     * Nacos 连不上时不抛异常（见类注释"降级启动"）。
     *
     * @return 数据源 bean（由容器管理 close）
     */
    @Bean
    public ReadableDataSource<String, List<DegradeRule>> materialDegradeRuleNacosDataSource() {
        // serverAddr 从环境变量取（R-1：不写死内网地址；默认 127.0.0.1:8848 与
        // application-dev.yaml 的 spring.cloud.nacos.server-addr 同口径）
        NacosDataSource<List<DegradeRule>> dataSource = new NacosDataSource<>(
                nacosServerAddr, "DEFAULT_GROUP", NACOS_DATA_ID, RULE_PARSER);
        SentinelProperty<List<DegradeRule>> property = dataSource.getProperty();
        // 监听器挂到 Sentinel 规则管理器：Nacos 变更 → 实时更新运行时规则；
        // 首次读取（Nacos 无配置）时 parser 已回退本地兜底规则（见 RULE_PARSER 注释），
        // 不会把规则清成空。Nacos 连不上时构造器只打 warn 不抛（降级启动，fail-open）。
        DegradeRuleManager.register2Property(property);
        log.info("[materialDegradeRuleNacosDataSource][Sentinel 熔断规则源已接 Nacos dataId={}（连接失败/未配置时降级为本地兜底规则）]",
                NACOS_DATA_ID);
        return dataSource;
    }

    /**
     * 注册 {@code SentinelResourceAspect} —— {@code @SentinelResource} 生效的前提。
     *
     * <p><b>为什么必须手动注册（2026-12-04 云端压测实测缺陷）</b>：
     * {@code sentinel-annotation-aspectj} jar <b>没有 spring.factories 自动配置</b>（解包验证），
     * Spring Boot 不会自动创建 {@code SentinelResourceAspect} Bean。缺了它，
     * {@code @SentinelResource} <b>静默不生效</b>——压测实证：慢调用占比 91.8%（均值 983ms）
     * 熔断仍不触发、fallback 0 次调用，而 Phase 2 单测直调 handler 不经过切面，掩盖了该缺陷。
     * 注册后 AOP 切面拦截 {@code @SentinelResource} 注解方法，熔断/限流/fallback 才真正接入。
     *
     * <p>依赖：{@code spring-boot-starter-aop}（基座已传递引入）+ {@code sentinel-annotation-aspectj}（本模块 pom 已引）。
     *
     * @return SentinelResourceAspect
     */
    @Bean
    public com.alibaba.csp.sentinel.annotation.aspectj.SentinelResourceAspect sentinelResourceAspect() {
        log.info("[sentinelResourceAspect][@SentinelResource 切面已注册（不注册则注解静默失效）]");
        return new com.alibaba.csp.sentinel.annotation.aspectj.SentinelResourceAspect();
    }

    /**
     * 本地兜底规则（启动即注册，Nacos 未配置/连不上时生效）
     *
     * <p>阈值依据见类注释（每个字段都有出处，不拍脑袋）。两套规则分别挂在两个资源上，
     * 资源名与 {@code @SentinelResource} 的 value 一一对应。
     *
     * @return 两套 {@link DegradeRule}
     */
    public static List<DegradeRule> defaultRules() {
        List<DegradeRule> rules = new ArrayList<>();
        // ===== 资源 1：预扣入口（写路径，Redis Lua 预扣）=====
        rules.add(degradeRule(RESOURCE_STOCK_PREDEDUCT, RuleConstant.DEGRADE_GRADE_RT, 500.0,
                0.5, 10, 60000, 10));
        rules.add(degradeRule(RESOURCE_STOCK_PREDEDUCT, RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO, 0.5,
                0.5, 10, 60000, 10));
        // ===== 资源 2：库存查询入口（读路径，DB 单表查询）=====
        rules.add(degradeRule(RESOURCE_STOCK_QUERY, RuleConstant.DEGRADE_GRADE_RT, 500.0,
                0.5, 10, 60000, 10));
        rules.add(degradeRule(RESOURCE_STOCK_QUERY, RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO, 0.5,
                0.5, 10, 60000, 10));
        return rules;
    }

    /**
     * 构造一条 {@link DegradeRule}（参数顺序固定，避免散落的 setter 顺序歧义）
     *
     * <p>API 已用 javap 核对 sentinel-core 1.8.9 字节码（{@code DegradeRule} 只有
     * {@code setGrade/setCount/setSlowRatioThreshold/setMinRequestAmount/setStatIntervalMs/setTimeWindow}），
     * 非凭记忆臆造（AGENTS §6.3）。慢调用规则的 count 即最大 RT（毫秒），
     * slowRatioThreshold 是慢调用比例阈值——这是 1.8.x 统一进 DegradeRule 后的字段语义
     * （旧版 slowRatioCircuitBreaker 风格已废弃）。
     *
     * @param resource            资源名（与 {@code @SentinelResource#value} 一致）
     * @param grade               熔断策略（{@link RuleConstant#DEGRADE_GRADE_RT} 或
     *                            {@link RuleConstant#DEGRADE_GRADE_EXCEPTION_RATIO}）
     * @param count               策略阈值（RT 策略 = 最大 RT 毫秒；异常比例策略 = 比例）
     * @param slowRatioThreshold  慢调用比例阈值（RT 策略专用；异常比例策略下无意义但无害）
     * @param minRequestAmount    最小请求数（统计窗口内不足该数不熔断）
     * @param statIntervalMs      统计窗口毫秒
     * @param timeWindow          熔断时长秒（OPEN → HALF_OPEN 的等待时间）
     * @return 规则对象
     */
    static DegradeRule degradeRule(String resource, int grade, double count, double slowRatioThreshold,
                                   int minRequestAmount, int statIntervalMs, int timeWindow) {
        return new DegradeRule(resource)
                .setGrade(grade)
                .setCount(count)
                .setSlowRatioThreshold(slowRatioThreshold)
                .setMinRequestAmount(minRequestAmount)
                .setStatIntervalMs(statIntervalMs)
                .setTimeWindow(timeWindow);
    }

    // 本地兜底规则的注册用 @PostConstruct：@Value 注入发生在 @PostConstruct 之前（Spring 生命周期保证），
    // 而 Nacos 数据源 @Bean 方法在配置类实例化完成后才执行（单例 bean 初始化阶段），两者顺序安全：
    // 先有本地兜底，再被 Nacos 数据源覆盖/实时更新。

    @PostConstruct
    public void registerLocalDefaultRules() {
        // 先注册本地规则兜底（fail-safe：Nacos 没配置时也有保护）；Nacos 数据源 bean
        // 初始化后若推送配置会覆盖（同一资源同一 grade 的规则按 DegradeRuleManager 语义合并更新）。
        // JSON 序列化打一遍是为了日志可读（DegradeRule.toString 不含全部字段）。
        List<DegradeRule> rules = defaultRules();
        DegradeRuleManager.loadRules(rules);
        log.info("[registerLocalDefaultRules][Sentinel 本地兜底熔断规则已注册 {} 条：{}]",
                rules.size(), JsonUtils.toJsonString(rules));
    }
}
