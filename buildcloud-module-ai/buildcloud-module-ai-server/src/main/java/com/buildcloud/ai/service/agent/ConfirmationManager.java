package com.buildcloud.ai.service.agent;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 高危操作确认管理器（W8-P16，P5）
 *
 * <h3>要解决的问题</h3>
 * <p>Agent 循环是**同步执行**的：遇到高危工具必须停下来等人批准。但 HTTP 请求不能一直挂着，
 * 所以需要一个「暂停 → 等信号 → 继续」的同步原语。</p>
 *
 * <h3>为什么用 CountDownLatch 而不是轮询数据库</h3>
 * <table border="1">
 *   <tr><th>方案</th><th>问题</th></tr>
 *   <tr><td>轮询 DB/Redis</td><td>要么延迟高（间隔长），要么压力大（间隔短）</td></tr>
 *   <tr><td><b>CountDownLatch</b></td><td>零延迟、零轮询、线程阻塞在信号量上（不占 CPU）</td></tr>
 * </table>
 *
 * <p><b>单实例限制（必须知道）</b>：这是进程内实现。如果 ai 服务部署多实例，
 * 「确认请求」可能打到另一台机器，找不到等待中的 latch。生产环境需要换成
 * Redis Pub/Sub 或数据库轮询。当前演示是单实例，够用。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class ConfirmationManager {

    /** 确认等待超时（秒）——超时视为拒绝 */
    private static final int TIMEOUT_SECONDS = 120;

    /** 等待中的确认：confirmationId → 等待槽 */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    /**
     * 创建一个待确认项并阻塞等待
     *
     * @param confirmationId 确认编号（前端用它回传结果）
     * @param toolName       工具名
     * @param arguments      参数
     * @param message        给用户看的确认文案
     * @param timeoutSeconds 超时秒数
     * @return true=批准，false=拒绝或超时
     */
    public boolean awaitApproval(String confirmationId, String toolName, String arguments,
                                 String message, int timeoutSeconds) {
        Pending p = new Pending(toolName, arguments, message);
        pending.put(confirmationId, p);
        try {
            log.info("[confirm][等待人工确认 id={} tool={} timeout={}s]",
                    confirmationId, toolName, timeoutSeconds);
            boolean signaled = p.latch.await(timeoutSeconds, TimeUnit.SECONDS);
            if (!signaled) {
                log.warn("[confirm][等待超时，视为拒绝 id={} tool={}]", confirmationId, toolName);
                return false;
            }
            Boolean approved = p.approved.get();
            log.info("[confirm][收到确认结果 id={} approved={}]", confirmationId, approved);
            return Boolean.TRUE.equals(approved);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[confirm][等待被中断，视为拒绝 id={}]", confirmationId);
            return false;
        } finally {
            pending.remove(confirmationId);
        }
    }

    /**
     * 提交确认结果（前端批准/拒绝后调用）
     *
     * @param confirmationId 确认编号
     * @param approved       true=批准执行，false=拒绝
     * @return false 表示该确认不存在或已超时
     */
    public boolean submit(String confirmationId, boolean approved) {
        Pending p = pending.get(confirmationId);
        if (p == null) {
            log.warn("[confirm][提交的确认不存在或已超时 id={}]", confirmationId);
            return false;
        }
        p.approved.set(approved);
        p.latch.countDown();
        return true;
    }

    /** 是否有等待中的确认（调试/监控用） */
    public boolean isPending(String confirmationId) {
        return pending.containsKey(confirmationId);
    }

    /** 当前等待中的确认数量 */
    public int pendingCount() {
        return pending.size();
    }

    /** 默认超时秒数 */
    public static int defaultTimeoutSeconds() {
        return TIMEOUT_SECONDS;
    }

    /**
     * 一个等待槽
     */
    private static class Pending {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Boolean> approved = new AtomicReference<>(null);
        final String toolName;
        final String arguments;
        final String message;

        Pending(String toolName, String arguments, String message) {
            this.toolName = toolName;
            this.arguments = arguments;
            this.message = message;
        }
    }
}
