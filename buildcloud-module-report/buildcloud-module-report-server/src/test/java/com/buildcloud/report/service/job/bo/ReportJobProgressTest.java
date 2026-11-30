package com.buildcloud.report.service.job.bo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ReportJobProgress} 的纯对象单测（**不起 Spring、不起库**，毫秒级）
 *
 * ========== 为什么断点逻辑要单独测到这么细 ==========
 *
 * "重跑跳过已完成分片"这条验收标准（任务书 ⑤）如果只靠集成测试验证，
 * 一旦 CI 里没有中间件就会被静默跳过（lessons L3-16：Skipped 增加而 BUILD SUCCESS）。
 * 而断点逻辑本身是**纯状态计算**，完全可以用一个零依赖单测钉死每一类边界：
 *
 * | 用例 | 防的缺陷 |
 * | --- | --- |
 * | 空进度 → 不跳过 | 首次执行被误判成"已完成"，导出 0 行却标记成功 |
 * | DONE → 跳过 | 断点失效，重跑把已完成分片再导一遍（重复行/浪费机器） |
 * | 重复 markDone 幂等 | 重跑时把已完成分片改回 RUNNING，二次写文件 |
 * | markRunning 不改已完成 | 同上，走另一条路径 |
 * | markFailed 不改已完成 | 重跑时某片失败把别的成功分片连带回退 |
 * | 损坏 JSON → 空进度 | 一个日志字段损坏就让整次导出永久失败 |
 *
 * @author buildcloud
 */
public class ReportJobProgressTest {

    @Test
    @DisplayName("空进度：任何分片都不跳过（首次执行会真的执行）")
    public void testEmpty_shouldNotSkip() {
        ReportJobProgress progress = ReportJobProgress.parse(null);
        for (int i = 0; i < 4; i++) {
            assertFalse(progress.shouldSkip(i), "分片 " + i + " 不该被跳过");
        }
        assertEquals(0, progress.completedCount());
        assertEquals(0, progress.totalDoneRows());
    }

    @Test
    @DisplayName("已完成分片必须跳过；未完成分片不跳过")
    public void testDone_shouldSkip() {
        ReportJobProgress progress = new ReportJobProgress();
        progress.markDone(0, 100);
        progress.markRunning(1, java.util.Collections.singletonList(2L));

        assertTrue(progress.shouldSkip(0), "已完成分片必须跳过（断点续跑的核心）");
        assertFalse(progress.shouldSkip(1), "进行中的分片不该跳过");
        assertFalse(progress.shouldSkip(2), "没开始的分片不该跳过");
        assertEquals(1, progress.completedCount());
        assertEquals(100, progress.totalDoneRows());
    }

    @Test
    @DisplayName("markDone 幂等：重复标记结果一致（行数以最后一次为准，不累加）")
    public void testMarkDone_idempotent() {
        ReportJobProgress progress = new ReportJobProgress();
        progress.markDone(1, 100);
        progress.markDone(1, 100);

        assertTrue(progress.shouldSkip(1));
        assertEquals(1, progress.completedCount(), "重复标记不能算成两个分片");
        assertEquals(100, progress.totalDoneRows(), "重复标记不能让行数翻倍");
    }

    @Test
    @DisplayName("markRunning 不能把已完成分片回退（状态单向）")
    public void testMarkRunning_cannotRevertDone() {
        ReportJobProgress progress = new ReportJobProgress();
        progress.markDone(0, 50);

        progress.markRunning(0, java.util.Collections.singletonList(9L));

        assertTrue(progress.shouldSkip(0), "已完成分片被 markRunning 回退 = 重跑会二次写同一片");
        assertEquals(50, progress.totalDoneRows());
    }

    @Test
    @DisplayName("markFailed 不能把已完成分片回退（否则重跑会重导成功的那片）")
    public void testMarkFailed_cannotRevertDone() {
        ReportJobProgress progress = new ReportJobProgress();
        progress.markDone(2, 70);

        progress.markFailed(2, 0);

        assertTrue(progress.shouldSkip(2));
        assertEquals(70, progress.totalDoneRows());
    }

    @Test
    @DisplayName("失败分片回到待执行（下次可重试），行数保留便于判断失败发生在中途")
    public void testMarkFailed_backToPending() {
        ReportJobProgress progress = new ReportJobProgress();
        progress.markRunning(3, java.util.Collections.singletonList(1L));
        progress.markFailed(3, 42);

        assertFalse(progress.shouldSkip(3), "失败分片必须可重试");
        assertEquals(ReportJobProgress.STATE_PENDING, (int) progress.getShard(3).getState());
        assertEquals(42, (int) progress.getShard(3).getRows());
    }

    @Test
    @DisplayName("JSON 往返：序列化 → 解析后状态与行数不变（断点靠库里的 JSON 恢复）")
    public void testJsonRoundTrip() {
        ReportJobProgress progress = new ReportJobProgress();
        progress.markRunning(0, java.util.Arrays.asList(1L, 2L));
        progress.markDone(0, 10);
        progress.markRunning(1, java.util.Collections.singletonList(3L));

        ReportJobProgress restored = ReportJobProgress.parse(progress.toJson());

        assertTrue(restored.shouldSkip(0));
        assertFalse(restored.shouldSkip(1));
        assertEquals(10, restored.totalDoneRows());
        assertEquals(java.util.Arrays.asList(1L, 2L), restored.getShard(0).getProjectIds());
    }

    @Test
    @DisplayName("损坏 JSON 降级为空进度（不抛异常：否则一个日志字段能让导出永久失败）")
    public void testParseCorrupted_fallbackToEmpty() {
        ReportJobProgress progress = ReportJobProgress.parse("{broken-json");
        assertFalse(progress.shouldSkip(0));
        assertEquals(0, progress.completedCount());
    }

    @Test
    @DisplayName("allCompleted：全部分片完成才为真（分片数 3 时检查 0/1/2）")
    public void testAllCompleted() {
        ReportJobProgress progress = new ReportJobProgress();
        progress.markDone(0, 1);
        progress.markDone(1, 1);
        assertFalse(progress.allCompleted(3), "缺分片 2，不应判定完成");

        progress.markDone(2, 1);
        assertTrue(progress.allCompleted(3));
    }

}
