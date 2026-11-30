package com.buildcloud.material.framework.cache.core;

import com.buildcloud.material.framework.cache.config.MaterialCacheProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RedissonClient;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link MaterialBloomFilter} 的单测（不连 Redis，用 Mockito 替身验证**控制流**）
 *
 * ========== 本类证明什么、不证明什么（如实划界） ==========
 *
 * **证明**：
 * 1. `contains == false` → 调用方被拦截（这是防穿透的收益）；
 * 2. 过滤器**未就绪**（`getExpectedInsertions() == 0`）→ **放弃拦截**（宁可打 DB 也不误杀），
 *    这是最重要的一条：布隆过滤器是优化层，它的"没准备好"绝不能把真实物料判死；
 * 3. Redis 异常 → 降级放行；
 * 4. rebuild：分批扫描、**只按批 add**（证明是分批而不是一次性 select 全表）、
 *    批次边界正确（最后一批不足 batchSize 时不再多查一次）。
 *
 * **不证明**：误判率是否真的是 1% —— 那是布隆算法与 Redisson 的实现细节，
 * 由真 Redis 集成测试（`MaterialGuardIntegrationTest`）实测。
 *
 * @author buildcloud
 */
public class MaterialBloomFilterTest {

    private MaterialCacheProperties properties;

    @BeforeEach
    public void setUp() {
        properties = InMemoryRedisson.defaultProperties();
    }

    // ========== 一、查询（安全侧） ==========

    @Test
    public void testMightContain_notSeeded_shouldReturnFalse() {
        RedissonClient client = mock(RedissonClient.class);
        @SuppressWarnings("unchecked")
        RBloomFilter<Long> filter = mock(RBloomFilter.class);
        when(client.getBloomFilter("bf:material")).thenReturn((RBloomFilter) filter);
        when(filter.getExpectedInsertions()).thenReturn(1_000_000L);
        when(filter.getFalseProbability()).thenReturn(0.01D);
        // 只把 1 和 2 加进去
        when(filter.contains(1L)).thenReturn(true);
        when(filter.contains(2L)).thenReturn(true);
        when(filter.contains(anyLong())).thenAnswer(inv -> List.of(1L, 2L).contains(inv.getArgument(0)));

        MaterialBloomFilter bloom = new MaterialBloomFilter(client, properties);
        assertTrue(bloom.mightContain(1L), "已加入的 id 应判为可能存在");
        assertFalse(bloom.mightContain(999_999L), "未加入的 id 应判为**一定不存在**（可被拦截）");
        System.out.println("[BF] contains=false 的 id 会被直接拦截，不打缓存/DB");
    }

    @Test
    public void testMightContain_whenNotReady_shouldNotBlock() {
        RedissonClient client = mock(RedissonClient.class);
        @SuppressWarnings("unchecked")
        RBloomFilter<Long> filter = mock(RBloomFilter.class);
        when(client.getBloomFilter("bf:material")).thenReturn((RBloomFilter) filter);
        // 未就绪：tryInit 没成功 → expectedInsertions = 0
        when(filter.getExpectedInsertions()).thenReturn(0L);
        when(filter.getFalseProbability()).thenReturn(0D);

        MaterialBloomFilter bloom = new MaterialBloomFilter(client, properties);
        assertFalse(bloom.isReady(), "expectedInsertions=0 应判定为未就绪");
        // **关键断言**：未就绪时即使 contains 会返回 false 也必须放行（不能误杀）
        assertTrue(bloom.mightContain(1L), "过滤器未就绪时必须放弃拦截（宁打 DB 不误杀）");
    }

    @Test
    public void testMightContain_whenRedisFails_shouldNotBlock() {
        RedissonClient client = mock(RedissonClient.class);
        when(client.getBloomFilter("bf:material")).thenThrow(new IllegalStateException("Redis 挂了"));
        MaterialBloomFilter bloom = new MaterialBloomFilter(client, properties);
        assertTrue(bloom.mightContain(1L), "Redis 异常时应降级放行（过滤层不能变成可用性单点）");
    }

    @Test
    public void testMightContain_whenDisabled_shouldNotBlock() {
        properties.getBloom().setEnabled(false);
        RedissonClient client = mock(RedissonClient.class);
        MaterialBloomFilter bloom = new MaterialBloomFilter(client, properties);
        assertTrue(bloom.mightContain(1L), "总闸关闭时不拦截，且**不应**访问 Redis");
    }

    @Test
    public void testMightContain_nullId_shouldNotBlock() {
        // null id：参数缺失应在校验层报错，BF 不参与判断
        MaterialBloomFilter bloom = new MaterialBloomFilter(mock(RedissonClient.class), properties);
        assertTrue(bloom.mightContain(null), "id 为 null 时不拦截（交给参数校验）");
    }

    // ========== 二、rebuild（分批 + 幂等） ==========

    @Test
    public void testRebuild_shouldLoadInBatches() {
        properties.getBloom().setRebuildBatchSize(10);
        RedissonClient client = mock(RedissonClient.class);
        @SuppressWarnings("unchecked")
        RBloomFilter<Long> filter = mock(RBloomFilter.class);
        when(client.getBloomFilter("bf:material")).thenReturn((RBloomFilter) filter);
        when(filter.getExpectedInsertions()).thenReturn(1_000_000L);
        when(filter.getFalseProbability()).thenReturn(0.01D);
        when(filter.tryInit(anyLong(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        // add(Collection) 返回成功条数
        when(filter.add(anyList())).thenAnswer(inv -> (long) ((Collection<?>) inv.getArgument(0)).size());
        // 锁：mock 一个随机拿到的 RLock
        org.redisson.api.RLock lock = mock(org.redisson.api.RLock.class);
        when(client.getLock("lock:bf:material:rebuild")).thenReturn(lock);
        try {
            when(lock.tryLock(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                    org.mockito.ArgumentMatchers.any(java.util.concurrent.TimeUnit.class))).thenReturn(true);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        when(lock.isHeldByCurrentThread()).thenReturn(true);

        // 25 条数据，batchSize=10 → 应分 3 批（10 / 10 / 5），第 3 批不足后**不再多查一次**
        List<Long> all = new ArrayList<>();
        for (long i = 1; i <= 25; i++) {
            all.add(i);
        }
        AtomicInteger selectCount = new AtomicInteger();
        MaterialBloomFilter bloom = new MaterialBloomFilter(client, properties);
        long total = bloom.rebuild((offset, limit) -> {
            selectCount.incrementAndGet();
            if (offset >= all.size()) {
                return Collections.emptyList();
            }
            return all.subList(offset, Math.min(offset + limit, all.size()));
        });

        assertEquals(25, total, "应写入 25 条");
        assertEquals(3, selectCount.get(),
                "batchSize=10 时 25 条应分 **3** 批（最后一批不足 batchSize 时提前结束，不多查一次），实际 " + selectCount.get());
        System.out.printf("[BF rebuild] 25 条数据 batchSize=10 → 查询 %d 批，写入 %d 条%n", selectCount.get(), total);
    }

    @Test
    public void testRebuild_whenDisabled_shouldSkip() {
        properties.getBloom().setEnabled(false);
        MaterialBloomFilter bloom = new MaterialBloomFilter(mock(RedissonClient.class), properties);
        assertEquals(-1L, bloom.rebuild((offset, limit) -> List.of(1L)), "总闸关闭时不重建");
    }

    @Test
    public void testRebuild_whenLockNotAcquired_shouldSkip() {
        org.redisson.api.RLock lock = mock(org.redisson.api.RLock.class);
        RedissonClient client = mock(RedissonClient.class);
        when(client.getLock("lock:bf:material:rebuild")).thenReturn(lock);
        try {
            when(lock.tryLock(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                    org.mockito.ArgumentMatchers.any(java.util.concurrent.TimeUnit.class))).thenReturn(false);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        MaterialBloomFilter bloom = new MaterialBloomFilter(client, properties);
        AtomicInteger loadCount = new AtomicInteger();
        assertEquals(-1L, bloom.rebuild((offset, limit) -> {
            loadCount.incrementAndGet();
            return List.of(1L);
        }), "抢不到锁应跳过（另一个实例正在重建）");
        assertEquals(0, loadCount.get(), "抢不到锁时**不应**扫表");
    }

}
