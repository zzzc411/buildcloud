package com.buildcloud.report.service.export;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分批迭代器骨架的语义单测（**纯对象**，不起库/不起 RPC）
 *
 * ========== 为什么这条比"能不能导出"更重要 ==========
 *
 * {@code null = 结束} / {@code 空列表 = 继续} 这条约定，是本 Phase 里**最容易写错、
 * 也最难在出事后发现**的地方：如果约定反了（把空批当结束），导出文件会少掉末尾用户，
 * 而任务照样标 DONE、行数照样"对得上"（因为没人知道应该更多）。所以用独立用例把它钉死。
 *
 * 另外钉住"连续空批防御"：数据源异常（游标推进失效）时不能死循环——
 * 在 XXL-Job 里那就是"该分片永不返回"，调度中心只能靠超时兜底。
 *
 * 实现方式：继承 {@code AbstractCursorIterator}（它会拿到外层工厂的隐式 this，
 * 但本用例不触碰外层的任何 @Resource 字段，所以无需 Spring 容器）。
 *
 * @author buildcloud
 */
public class CursorIteratorContractTest {

    /**
     * 按脚本吐出预设页的迭代器（同时验证模板方法对子类的最小要求只有 fetchNext + batchSize）
     */
    private static final class ScriptedIterator extends RpcReportDataSourceFactory.AbstractCursorIterator {

        private final List<List<?>> pages;

        private final int pageSize;

        private int cursor;

        ScriptedIterator(RpcReportDataSourceFactory factory, List<List<?>> pages, int pageSize) {
            factory.super();
            this.pages = pages;
            this.pageSize = pageSize;
        }

        @Override
        protected List<?> fetchNext() {
            if (cursor >= pages.size()) {
                return null;
            }
            return pages.get(cursor++);
        }

        @Override
        protected int batchSize() {
            // pageSize <= 0 时**委托父类默认实现**（回落 1），用于验证破配置下的兜底口径
            return pageSize <= 0 ? super.batchSize() : pageSize;
        }

        /**
         * 直接调用父类默认实现（验证"配置缺失/非法时回落为 1"）
         *
         * @return 父类默认实现的结果
         */
        int superBatchSize() {
            return super.batchSize();
        }
    }

    private ScriptedIterator iterator(List<List<?>> pages, int pageSize) {
        return new ScriptedIterator(new RpcReportDataSourceFactory(), pages, pageSize);
    }

    @Test
    public void testEmptyPage_doesNotEndIteration() {
        // 三页：空、2 行、结束。若把"空页"当结束，就会只导出 0 行
        ScriptedIterator it = iterator(Arrays.asList(
                Arrays.asList(),
                Arrays.asList("a", "b"),
                null), 10);

        List<?> first = it.nextBatch();
        assertEquals(0, first.size(), "空页应原样返回，不结束");
        List<?> second = it.nextBatch();
        assertEquals(2, second.size());
        assertEquals(null, it.nextBatch(), "null 才是结束");
        assertEquals(2, it.fetchedRows());
    }

    @Test
    public void testNull_endsIteration_andStaysEnded() {
        ScriptedIterator it = iterator(Arrays.asList(Arrays.asList("only"), null), 10);
        assertEquals(1, it.nextBatch().size());
        assertEquals(null, it.nextBatch());
        // 结束之后再取必须还是 null（执行器的 while 循环靠这一点退出）
        assertEquals(null, it.nextBatch());
        assertEquals(1, it.fetchedRows());
    }

    @Test
    public void testConsecutiveEmptyPages_throwsInsteadOfLoopingForever() {
        // 连续空页超过上限（游标推进失效的典型症状）→ 抛错，而不是无限循环
        ScriptedIterator it = iterator(Arrays.asList(
                Arrays.asList(), Arrays.asList(), Arrays.asList(), Arrays.asList(), Arrays.asList(),
                Arrays.asList()), 10);

        int emptyPagesReturned = 0;
        try {
            while (true) {
                List<?> page = it.nextBatch();
                if (page == null) {
                    break;
                }
                emptyPagesReturned++;
            }
        } catch (Exception expected) {
            // 期望走到这里（业务异常：数据源返回空响应）
            assertTrue(emptyPagesReturned >= RpcReportDataSourceFactory.AbstractCursorIterator
                            .MAX_CONSECUTIVE_EMPTY_PAGES,
                    "应在连续空页超限后才抛错，实际空页数=" + emptyPagesReturned);
            return;
        }
        throw new AssertionError("连续空页必须抛异常终止，实际正常结束（会有死循环风险）");
    }

    @Test
    public void testFetchedRows_accumulatesAcrossPages() {
        ScriptedIterator it = iterator(Arrays.asList(
                Arrays.asList("a", "b", "c"), Arrays.asList("d"), null), 3);
        it.nextBatch();
        it.nextBatch();
        it.nextBatch();
        assertEquals(4, it.fetchedRows());
    }

    @Test
    public void testEmptyPages_doNotThrow_belowLimit() {
        // 少于上限的空页是合法的（某个项目没有数据），不能抛错
        ScriptedIterator it = iterator(Arrays.asList(Arrays.asList(), Arrays.asList("x"), null), 10);
        assertEquals(0, it.nextBatch().size());
        assertEquals(1, it.nextBatch().size());
        assertEquals(null, it.nextBatch());
    }

    @Test
    public void testIllegalBatchSize_fallsBackToOne() {
        // 直接用父类默认实现（reportJobProperties 未注入 → 回落 1；配置成 0 也回落 1）。
        // batchSize 为 0 会让"不足一批即结束"的判定永远不成立，从而多取一轮甚至死循环。
        ScriptedIterator it = iterator(Arrays.asList(Arrays.asList("a")), 0);
        assertEquals(1, it.superBatchSize(), "非法/缺失配置必须回落为 1");
    }

}
