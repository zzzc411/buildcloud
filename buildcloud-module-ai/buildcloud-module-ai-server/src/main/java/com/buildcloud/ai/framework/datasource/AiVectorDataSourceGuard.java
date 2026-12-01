package com.buildcloud.ai.framework.datasource;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.Arrays;

/**
 * 启动期守卫：确认基座主数据源没被 AI 向量源掀掉（W7-P1）
 *
 * <h3>这个守卫存在的原因（以及它立了大功）</h3>
 * <p>W6-P2 分片数据源曾踩过一次：容器里多出一个任意 {@code DataSource} 类型的 bean，
 * 基座 {@code DynamicDataSourceAutoConfiguration} 的 {@code @ConditionalOnMissingBean} 就会
 * <b>静默跳过</b>，所有业务 SQL 打错库（表象是「表不存在」，日志里没有任何报错）。</p>
 *
 * <p>本守卫把教训固化成启动断言。**W7-P1 开发时它当场拦住了同一类错误**：初版把 PG 数据源
 * 写成 {@code @Bean}，启动时报「主数据源 bean [dataSource]] 不存在，容器内只有
 * [aiVectorDataSource]」——如果没这个断言，会在第一个业务请求时才以「表不存在」的形式暴露。
 * 此后方案已改为 {@link AiVectorDataSourceFactory}（PG 数据源不进容器），本守卫继续保留，
 * 用于防止**将来**有人再往容器里塞 DataSource bean。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class AiVectorDataSourceGuard implements SmartInitializingSingleton {

    /** 基座主数据源的 bean 名（基座约定，见 DynamicDataSourceAutoConfiguration） */
    private static final String PRIMARY_DATA_SOURCE_BEAN_NAME = "dataSource";

    /** 基座主数据源的期望类型关键字（多数据源路由） */
    private static final String EXPECTED_PRIMARY_TYPE = "DynamicRoutingDataSource";

    private final ApplicationContext applicationContext;

    public AiVectorDataSourceGuard(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    @Override
    public void afterSingletonsInstantiated() {
        String[] dataSourceBeanNames = applicationContext.getBeanNamesForType(DataSource.class);
        log.info("[ai-vector-guard][容器内的 DataSource bean 名单={}]", Arrays.toString(dataSourceBeanNames));

        // 断言一：基座主数据源必须在
        if (!Arrays.asList(dataSourceBeanNames).contains(PRIMARY_DATA_SOURCE_BEAN_NAME)) {
            throw new IllegalStateException(
                    "基座主数据源 bean [dataSource] 不存在！有 DataSource 类型的 bean 掀掉了基座的"
                            + " DynamicDataSourceAutoConfiguration（@ConditionalOnMissingBean 被触发）。"
                            + "排查：AI 的 PG 数据源必须走 AiVectorDataSourceFactory（不进 Spring 容器），"
                            + "不能声明成 @Bean——@Lazy / @Primary / 返回具体类型都绕不过条件判断（实测）。"
                            + "当前容器内的 DataSource bean：" + Arrays.toString(dataSourceBeanNames));
        }

        // 断言二：主数据源必须是基座的多数据源路由，而不是被替换成了别的东西
        DataSource primary = applicationContext.getBean(PRIMARY_DATA_SOURCE_BEAN_NAME, DataSource.class);
        String primaryType = primary.getClass().getSimpleName();
        if (!primaryType.contains(EXPECTED_PRIMARY_TYPE)) {
            throw new IllegalStateException(
                    "基座主数据源类型异常：期望包含 [" + EXPECTED_PRIMARY_TYPE + "]，实际 [" + primaryType + "]。"
                            + "这说明主数据源被替换了，业务 SQL 将路由到错误的数据源。");
        }

        // 断言三：容器里除了主数据源不应该再有别的 DataSource（允许存在但必须知情）
        if (dataSourceBeanNames.length > 1) {
            log.warn("[ai-vector-guard][容器内存在多个 DataSource bean={}，请确认这是有意为之"
                    + "（基座主数据源装配成功，故不阻断，但多数据源通常是错误来源）]", Arrays.toString(dataSourceBeanNames));
        }

        log.info("[ai-vector-guard][启动断言通过] 主数据源类型={}，PG 向量源走工厂未进容器，隔离正常", primaryType);
    }
}
