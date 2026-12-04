package cn.iocoder.yudao.gateway.framework.sentinel;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.alibaba.csp.sentinel.adapter.gateway.common.SentinelGatewayConstants;
import com.alibaba.csp.sentinel.adapter.gateway.common.api.ApiDefinition;
import com.alibaba.csp.sentinel.adapter.gateway.common.api.ApiPathPredicateItem;
import com.alibaba.csp.sentinel.adapter.gateway.common.api.GatewayApiDefinitionManager;
import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayFlowRule;
import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayParamFlowItem;
import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayRuleManager;
import com.alibaba.csp.sentinel.adapter.gateway.sc.SentinelGatewayFilter;
import com.alibaba.csp.sentinel.adapter.gateway.sc.callback.GatewayCallbackManager;
import com.alibaba.csp.sentinel.adapter.gateway.sc.exception.SentinelGatewayBlockExceptionHandler;
import com.alibaba.csp.sentinel.datasource.Converter;
import com.alibaba.csp.sentinel.datasource.ReadableDataSource;
import com.alibaba.csp.sentinel.datasource.nacos.NacosDataSource;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.TypeReference;

/**
 * 网关层 Sentinel 限流配置（ADR-008 / plan-sp-resilience Phase 1）
 *
 * 1. 规则：login-api 按 IP 10 次/秒；business-api 按 IP 100 次/秒；再加全局 QPS 兜底；
 *    IP 维度通过 {@link GatewayFlowRule#setParamItem} + PARAM_PARSE_STRATEGY_CLIENT_IP 实现，
 *    参数提取由 {@link SentinelGatewayFilter} 内置的 {@code ServerWebExchangeItemParser} 完成（无需手动注册）；
 * 2. 规则源：优先 Nacos dataId {@code buildcloud-sentinel-gateway-rules}（group=DEFAULT_GROUP，5s 刷新）；
 *    Nacos 不可用时仅打 warn 降级为内置规则（fail-open），不影响网关启动；
 * 3. 过滤器 order = -90，排在鉴权过滤器（TokenAuthenticationFilter，order = -100）之后；
 * 4. 开关：{@code buildcloud.sentinel.enabled}，默认 true，本地无 Nacos 可一键关闭。
 *
 * @author 筑云
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "buildcloud.sentinel.enabled", havingValue = "true", matchIfMissing = true)
public class SentinelGatewayConfig {

    private static final Logger log = LoggerFactory.getLogger(SentinelGatewayConfig.class);

    /**
     * 自定义 API 分组：登录接口
     */
    public static final String API_LOGIN = "login-api";

    /**
     * 自定义 API 分组：业务接口（其余 /admin-api/**）
     */
    public static final String API_BUSINESS = "business-api";

    /**
     * 登录接口路径
     */
    public static final String PATH_LOGIN = "/admin-api/system/auth/login";

    /**
     * 业务接口前缀（登录接口之外的所有 admin-api）
     */
    public static final String PATH_BUSINESS_PREFIX = "/admin-api/";

    /**
     * 登录接口按 IP 限流阈值（次/秒）
     */
    public static final double LOGIN_QPS_PER_IP = 10;

    /**
     * 业务接口按 IP 限流阈值（次/秒）
     */
    public static final double BUSINESS_QPS_PER_IP = 100;

    /**
     * 全局 QPS 兜底阈值（不区分 IP）
     */
    public static final double GLOBAL_QPS = 1000;

    /**
     * Nacos 规则 dataId
     */
    public static final String NACOS_DATA_ID = "buildcloud-sentinel-gateway-rules";

    /**
     * Sentinel 过滤器 order：必须大于 -100（TokenAuthenticationFilter 的 order）
     */
    public static final int SENTINEL_FILTER_ORDER = -90;

    /**
     * Nacos 规则刷新间隔（秒）
     */
    private static final long NACOS_REFRESH_INTERVAL_SEC = 5;

    @Value("${spring.cloud.nacos.server-addr:127.0.0.1:8848}")
    private String nacosServerAddr;

    @Value("${spring.cloud.nacos.config.group:DEFAULT_GROUP}")
    private String nacosGroup;

    /**
     * Sentinel 网关过滤器：进行限流判定，排在鉴权之后（order > -100）
     */
    @Bean
    public SentinelGatewayFilter sentinelGatewayFilter() {
        return new SentinelGatewayFilter(SENTINEL_FILTER_ORDER);
    }

    /**
     * BlockException 处理器：把限流响应统一为 CommonResult。
     *
     * ViewResolver 必须用 ObjectProvider 宽松注入：本项目网关（纯 API 网关，无视图渲染）
     * 没有任何 ViewResolver bean，强注入会在启动期抛
     * {@code No qualifying bean of type 'ViewResolver'}（2026-12-04 云端部署实测踩坑，
     * 已回滚后修复）。Sentinel 官方自动配置同样用 ObjectProvider 处理此依赖。
     */
    @Bean
    public SentinelGatewayBlockExceptionHandler sentinelGatewayBlockExceptionHandler(
            org.springframework.beans.factory.ObjectProvider<org.springframework.web.reactive.result.view.ViewResolver> viewResolverProvider,
            org.springframework.http.codec.ServerCodecConfigurer serverCodecConfigurer) {
        return new SentinelGatewayBlockExceptionHandler(
                viewResolverProvider.orderedStream().toList(), serverCodecConfigurer);
    }

    /**
     * 应用启动时初始化：API 分组 + 限流规则 + Block 处理器 + Nacos 规则源。
     * 必须用 @PostConstruct 而非构造器：@Value 字段在构造器执行时还未注入（会拿到 null）。
     */
    @jakarta.annotation.PostConstruct
    public void init() {
        initGatewayApiDefinitions();
        initGatewayFlowRules();
        GatewayCallbackManager.setBlockHandler(new SentinelBlockRequestHandler());
        initNacosDataSource();
    }

    /**
     * 注册自定义 API 分组：
     * login-api = 精确匹配 /admin-api/system/auth/login；
     * business-api = 前缀匹配 /admin-api/（登录接口之后注册会被前缀覆盖，故 login 规则阈值更小、单独分组）
     */
    private void initGatewayApiDefinitions() {
        Set<ApiDefinition> definitions = new HashSet<>();

        ApiDefinition loginApi = new ApiDefinition(API_LOGIN)
                .setPredicateItems(new HashSet<>());
        loginApi.getPredicateItems().add(new ApiPathPredicateItem()
                .setPattern(PATH_LOGIN)
                .setMatchStrategy(SentinelGatewayConstants.URL_MATCH_STRATEGY_EXACT));
        definitions.add(loginApi);

        ApiDefinition businessApi = new ApiDefinition(API_BUSINESS)
                .setPredicateItems(new HashSet<>());
        businessApi.getPredicateItems().add(new ApiPathPredicateItem()
                .setPattern(PATH_BUSINESS_PREFIX)
                .setMatchStrategy(SentinelGatewayConstants.URL_MATCH_STRATEGY_PREFIX));
        definitions.add(businessApi);

        GatewayApiDefinitionManager.loadApiDefinitions(definitions);
        log.info("[SentinelGatewayConfig] API 分组注册完成: login-api + business-api");
    }

    /**
     * 注册网关限流规则：
     * 1. login-api：10 QPS per IP；
     * 2. business-api：100 QPS per IP；
     * 3. business-api 全局 QPS 兜底 1000（不设 paramItem，即不区分来源）。
     */
    private void initGatewayFlowRules() {
        Set<GatewayFlowRule> rules = new HashSet<>();

        rules.add(buildIpFlowRule(API_LOGIN, LOGIN_QPS_PER_IP));
        rules.add(buildIpFlowRule(API_BUSINESS, BUSINESS_QPS_PER_IP));
        // 全局 QPS 兜底：同资源只能一条规则生效，兜底挂在 business-api 上，靠 count 差异 + 无 paramItem 表达全局口径。
        // 注意：Sentinel 对同一 resource 的多条 GatewayFlowRule 是按「逐条匹配」语义，
        // paramItem 为空时按全局 QPS 判定；两条规则同时存在时取先触发者，符合「全局兜底」意图。
        GatewayFlowRule globalRule = new GatewayFlowRule(API_BUSINESS)
                .setCount(GLOBAL_QPS)
                .setIntervalSec(1)
                .setGrade(com.alibaba.csp.sentinel.slots.block.RuleConstant.FLOW_GRADE_QPS);
        rules.add(globalRule);

        GatewayRuleManager.loadRules(rules);
        log.info("[SentinelGatewayConfig] 限流规则注册完成: login={} QPS/IP, business={} QPS/IP, 全局兜底={} QPS",
                LOGIN_QPS_PER_IP, BUSINESS_QPS_PER_IP, GLOBAL_QPS);
    }

    /**
     * 构造按 IP 维度限流的规则
     *
     * @param resource 资源名（API 分组名或路由 ID）
     * @param count    每秒请求数
     */
    public static GatewayFlowRule buildIpFlowRule(String resource, double count) {
        GatewayParamFlowItem paramItem = new GatewayParamFlowItem()
                .setParseStrategy(SentinelGatewayConstants.PARAM_PARSE_STRATEGY_CLIENT_IP)
                .setFieldName("remoteAddress"); // 占位字段；CLIENT_IP 策略下由 ServerWebExchangeItemParser.getRemoteAddress 取值
        return new GatewayFlowRule(resource)
                .setResourceMode(SentinelGatewayConstants.RESOURCE_MODE_CUSTOM_API_NAME)
                .setGrade(com.alibaba.csp.sentinel.slots.block.RuleConstant.FLOW_GRADE_QPS)
                .setCount(count)
                .setIntervalSec(1)
                .setControlBehavior(com.alibaba.csp.sentinel.slots.block.RuleConstant.CONTROL_BEHAVIOR_DEFAULT)
                .setParamItem(paramItem);
    }

    /**
     * 从 Nacos 拉取网关限流规则（JSON -> List<GatewayFlowRule>），5 秒刷新。
     *
     * 两层降级（2026-12-04 云端压测实测缺陷修复）：
     * 1. dataId 不存在时 NacosDataSource 会以 null 调 converter 并推空集，**清空运行时规则**
     *    （压测实证：内置 3 条规则被清空，10 QPS/IP 名存实亡）。converter 对 null/空白
     *    返回 null，由 filter 属性监听侧判断——这里让 converter 抛出信号异常不可取，
     *    正确做法是 converter 返回 null 时 register2Property 的属性不生效，
     *    故 converter 对 null 返回「当前内置规则」保持兜底；
     * 2. Nacos 不可用（连接失败）：catch Throwable 打 warn，保留内置规则（fail-open）。
     */
    private void initNacosDataSource() {
        try {
            Converter<String, Set<GatewayFlowRule>> converter = source -> {
                if (source == null || source.isBlank()) {
                    // dataId 不存在（initial config is null）：回退内置兜底规则，绝不让空集清空保护
                    log.warn("[initNacosDataSource][Nacos 配置为空（dataId 未发布），回退内置兜底规则 dataId={}]", NACOS_DATA_ID);
                    return buildLocalDefaultRules();
                }
                Set<GatewayFlowRule> parsed = JSON.parseObject(source, new TypeReference<Set<GatewayFlowRule>>() {});
                if (parsed == null || parsed.isEmpty()) {
                    log.warn("[initNacosDataSource][Nacos 配置解析为空集，回退内置兜底规则 dataId={}]", NACOS_DATA_ID);
                    return buildLocalDefaultRules();
                }
                return parsed;
            };
            ReadableDataSource<String, Set<GatewayFlowRule>> dataSource = new NacosDataSource<>(
                    nacosServerAddr, nacosGroup, NACOS_DATA_ID, converter);
            GatewayRuleManager.register2Property(dataSource.getProperty());
            log.info("[SentinelGatewayConfig] Nacos 规则源已接入: serverAddr={}, group={}, dataId={}, 刷新间隔={}s",
                    nacosServerAddr, nacosGroup, NACOS_DATA_ID, NACOS_REFRESH_INTERVAL_SEC);
        } catch (Throwable ex) { // 必须兜住 Throwable：Nacos 客户端连接失败抛 Error 级别的异常链，不能让网关起不来
            log.warn("[SentinelGatewayConfig] Nacos 规则源不可用，降级为内置限流规则（fail-open）。serverAddr={}, dataId={}, 原因: {}",
                    nacosServerAddr, NACOS_DATA_ID, ex.getMessage());
        }
    }

    /**
     * 本地兜底限流规则（与 initGatewayFlowRules 同源；Nacos 为空/不可用时保持保护不裸奔）
     */
    private Set<GatewayFlowRule> buildLocalDefaultRules() {
        Set<GatewayFlowRule> rules = new HashSet<>();
        rules.add(buildIpFlowRule(API_LOGIN, LOGIN_QPS_PER_IP));
        rules.add(buildIpFlowRule(API_BUSINESS, BUSINESS_QPS_PER_IP));
        rules.add(new GatewayFlowRule(API_BUSINESS)
                .setCount(GLOBAL_QPS)
                .setIntervalSec(1)
                .setGrade(com.alibaba.csp.sentinel.slots.block.RuleConstant.FLOW_GRADE_QPS));
        return rules;
    }

    // ============ 供测试使用的规则快照读取 ============

    public static Supplier<Set<GatewayFlowRule>> currentRules() {
        return GatewayRuleManager::getRules;
    }

}
