package com.buildcloud.ai.service.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 高危操作确认管理器单元测试（W8-P16，P5）
 *
 * <p>用多线程模拟「循环线程等待」+「用户线程提交结果」的真实场景。</p>
 *
 * @author buildcloud
 */
public class ConfirmationManagerTest {

    @Test
    @DisplayName("批准：等待线程收到 true")
    public void testApproved() throws Exception {
        ConfirmationManager mgr = new ConfirmationManager();
        String id = "confirm-1";
        AtomicBoolean result = new AtomicBoolean(false);
        CountDownLatch done = new CountDownLatch(1);

        // 模拟 Agent 循环线程：等待确认
        new Thread(() -> {
            result.set(mgr.awaitApproval(id, "delete_temp_document", "{}", "确认删除？", 5));
            done.countDown();
        }).start();

        // 等它进入等待状态
        Thread.sleep(200);
        assertTrue(mgr.isPending(id), "应该有等待中的确认");

        // 模拟用户批准
        assertTrue(mgr.submit(id, true));

        assertTrue(done.await(3, TimeUnit.SECONDS), "等待线程应在 3 秒内返回");
        assertTrue(result.get(), "批准后应返回 true");
        assertFalse(mgr.isPending(id), "确认完成后应清理");
    }

    @Test
    @DisplayName("拒绝：等待线程收到 false")
    public void testRejected() throws Exception {
        ConfirmationManager mgr = new ConfirmationManager();
        String id = "confirm-2";
        AtomicBoolean result = new AtomicBoolean(true);
        CountDownLatch done = new CountDownLatch(1);

        new Thread(() -> {
            result.set(mgr.awaitApproval(id, "delete_temp_document", "{}", "确认删除？", 5));
            done.countDown();
        }).start();

        Thread.sleep(200);
        assertTrue(mgr.submit(id, false));

        assertTrue(done.await(3, TimeUnit.SECONDS));
        assertFalse(result.get(), "拒绝后应返回 false");
    }

    @Test
    @DisplayName("超时：等待线程返回 false（视为拒绝）")
    public void testTimeout() throws Exception {
        ConfirmationManager mgr = new ConfirmationManager();
        // 超时 1 秒，没人提交
        long start = System.currentTimeMillis();
        boolean approved = mgr.awaitApproval("confirm-3", "delete_temp_document", "{}", "确认？", 1);
        long elapsed = System.currentTimeMillis() - start;

        assertFalse(approved, "超时应视为拒绝");
        assertTrue(elapsed >= 900, "应真的等了约 1 秒，实际 " + elapsed + "ms");
        assertTrue(elapsed < 3000, "不该等太久");
        assertFalse(mgr.isPending("confirm-3"), "超时后应清理");
    }

    @Test
    @DisplayName("提交不存在的确认返回 false")
    public void testSubmitUnknown() {
        ConfirmationManager mgr = new ConfirmationManager();
        assertFalse(mgr.submit("not-exist", true), "不存在的确认应返回 false");
    }

    @Test
    @DisplayName("并发多个确认互不干扰")
    public void testConcurrentConfirmations() throws Exception {
        ConfirmationManager mgr = new ConfirmationManager();
        int n = 3;
        AtomicBoolean[] results = new AtomicBoolean[n];
        CountDownLatch done = new CountDownLatch(n);

        for (int i = 0; i < n; i++) {
            results[i] = new AtomicBoolean(false);
            final int idx = i;
            new Thread(() -> {
                results[idx].set(mgr.awaitApproval(
                        "c" + idx, "tool", "{}", "确认？", 5));
                done.countDown();
            }).start();
        }

        Thread.sleep(300);
        assertEquals(n, mgr.pendingCount(), "应有 " + n + " 个等待中");

        // 全部批准
        for (int i = 0; i < n; i++) {
            assertTrue(mgr.submit("c" + i, true));
        }

        assertTrue(done.await(3, TimeUnit.SECONDS));
        for (int i = 0; i < n; i++) {
            assertTrue(results[i].get(), "第 " + i + " 个应被批准");
        }
        assertEquals(0, mgr.pendingCount());
    }

    @Test
    @DisplayName("默认超时 120 秒")
    public void testDefaultTimeout() {
        assertEquals(120, ConfirmationManager.defaultTimeoutSeconds());
    }
}
