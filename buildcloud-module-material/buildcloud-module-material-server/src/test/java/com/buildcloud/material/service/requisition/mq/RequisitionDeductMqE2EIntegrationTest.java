package com.buildcloud.material.service.requisition.mq;

import cn.iocoder.yudao.framework.tenant.core.context.TenantContextHolder;
import com.buildcloud.material.dal.dataobject.requisition.RequisitionDO;
import com.buildcloud.material.dal.mysql.requisition.RequisitionMapper;
import com.buildcloud.material.enums.stock.RequisitionMqConstants;
import jakarta.annotation.Resource;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.support.MessageBuilder;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **真 RocketMQ + 真 MySQL** 的 V2 扣减最小闭环集成测试（W6-P5 缺陷 1 的验收底座）
 *
 * <h3>为什么必须"真 MQ + 真库"（现有单测的盲区）</h3>
 * 现有 {@code RequisitionDeductTransactionServiceTest} / {@code RequisitionDeductFailFastTest} 都是 H2 + 直接调代理方法，
 * 它们证明的是"事务服务的契约"，但**证明不了下面这些**——而压测里 3390 单只扣 1 单的缺陷正好落在这些缝隙里：
 * <pre>
 *   ① 消费线程有没有租户上下文 → 决定多租户插件拼进 SQL 的 tenant_id 对不对；
 *   ② 消息真发出去 / 真被消费了吗（生产 → Broker → 消费）→ H2 单测里 ListenerContainer 根本没起；
 *   ③ 真库上「单据状态 / 库存 / 流水」是不是同一个事务、同生同死；
 *   ④ 流水真落到了哪张物理表（单表 bc_stock_log 还是分片表）。
 * </pre>
 *
 * <h3>本类验证的最小闭环（一条消息走完全程）</h3>
 * <pre>
 *   造数：项目 + 物料 + 期初库存 100（真库，事务外提交）
 *   发一条**真** RocketMQ 事务消息（RocketMQTemplate#sendMessageInTransaction，与生产同一入口）
 *        ↓ Broker
 *   真消费者 RequisitionDeductConsumer 收到（TenantRocketMQConsumeMessageHook 恢复租户上下文）
 *        ↓
 *   断言（轮询真库，最多 30 秒）：
 *     a) 库存 100 → 70（DB 真扣了 30）
 *     b) bc_stock_log 恰好 1 条 biz_type=2 流水：quantity=-30、balance_after=70、biz_no=reqNo
 *     c) 单据状态 1 → 2（已扣减）
 *     d) 期初 + Σ流水 == available_qty（账平）
 * </pre>
 *
 * <h3>⚠ 本类踩到的第一个坑：多租户上下文</h3>
 * 本测试类**不是** HTTP 请求，没有 {@code TenantIdContextWebFilter} 自动设置租户。
 * 第一版没经验，`@AfterEach` 的清理 SQL 直接报
 * {@code NullPointerException: TenantContextHolder 不存在租户编号} —— 因为多租户插件对
 * {@code TenantBaseDO} 实体（bc_requisition / bc_stock_log …）的任何 SQL 都会调
 * {@code getRequiredTenantId()}。
 * 这恰好从反面证明了：**消费线程必须有租户上下文**，否则也是同样的 NPE。
 * 所以本类在 {@code @BeforeEach} 里显式设租户、{@code @AfterEach} 里恢复/清理，
 * 并且用 {@code JdbcTemplate}（**不走** MyBatis 的多租户插件）做清理读，避免"清理依赖被测的租户机制"。
 *
 * <h3>跳过策略（lessons L3-16：不许把 skip 当 pass）</h3>
 * 探活读 {@code System.getProperty(k, System.getenv(k))}，**同时兼容** {@code -D} 与 {@code cmd set}；
 * 连不上 MySQL / RocketMQ 时整类 {@code @EnabledIf} 跳过，**汇报时必须声明 Skipped 数量与原因**。注入示例：
 * <pre>
 *   cmd /c "set BC_TEST_MYSQL_PASSWORD=******&& set MYSQL_PASSWORD=******&& ^
 *           set BC_TEST_ROCKETMQ_NAME_SERVER=127.0.0.1:9876&& ^
 *           mvn -pl buildcloud-module-material/buildcloud-module-material-server test -Dtest=RequisitionDeductMqE2EIntegrationTest"
 * </pre>
 *
 * <h3>数据隔离</h3>
 * 每次用独立物料号（810000+随机）与随机单号；测试结束（含失败）在 finally 里清理自己造的那几行，
 * 不碰 8001 压测段与 9001 演示段。
 *
 * @author buildcloud
 */
@EnabledIf("infrastructureAvailable")
@SpringBootTest(classes = com.buildcloud.material.MaterialServerApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // 只验证扣减消费链路：关掉分片（流水写单表，断言口径最简单）、关掉 XXL-Job
                "buildcloud.material.sharding.enabled=false",
                "xxl.job.enabled=false"
        })
public class RequisitionDeductMqE2EIntegrationTest {

    private static final String HOST = env("BC_TEST_MYSQL_HOST", "127.0.0.1");

    private static final String PORT = env("BC_TEST_MYSQL_PORT", "13306");

    private static final String USER = env("BC_TEST_MYSQL_USER", "yudao");

    private static final String PASSWORD = env("BC_TEST_MYSQL_PASSWORD", "");

    private static final String DATABASE = env("BC_TEST_MYSQL_DATABASE", "ruoyi-vue-pro");

    /**
     * 本类专用项目段位（压测 8001 / 演示 9001 / 探针 99xxxxx 之外）
     */
    private static final long PROJECT_ID = 8100L;

    private static final long TENANT_ID = 1L;

    private static final BigDecimal INITIAL_STOCK = new BigDecimal("100");

    private static final BigDecimal DEDUCT_QTY = new BigDecimal("30");

    private static final long WAIT_TIMEOUT_MILLIS = 30_000L;

    private static final String DESTINATION = RequisitionMqConstants.TOPIC_REQUISITION_DEDUCT
            + ":" + RequisitionMqConstants.TAG_REQUISITION_DEDUCT;

    private final long materialId = 810000L + (Math.abs(UUID.randomUUID().getLeastSignificantBits()) % 90_000L);

    private final String reqNo = "REQ-E2E-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase();

    @Resource
    private RocketMQTemplate rocketMQTemplate;

    @Resource
    private RequisitionMapper requisitionMapper;

    @Resource
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    public void setUpTenant() {
        // 本类不是 HTTP 请求，没有 TenantIdContextWebFilter 兜底；多租户插件的每一次 SQL 都要它
        TenantContextHolder.setTenantId(TENANT_ID);
    }

    @AfterEach
    public void cleanUp() {
        // 清理走 JdbcTemplate（不经 MyBatis 多租户插件），避免"清理依赖被测机制"
        jdbcTemplate.update("DELETE FROM bc_stock_log WHERE project_id = ? AND material_id = ?",
                PROJECT_ID, materialId);
        jdbcTemplate.update("DELETE FROM bc_requisition_item WHERE material_id = ?", materialId);
        jdbcTemplate.update("DELETE FROM bc_requisition WHERE req_no = ?", reqNo);
        jdbcTemplate.update("DELETE FROM bc_material_stock WHERE project_id = ? AND material_id = ?",
                PROJECT_ID, materialId);
        TenantContextHolder.clear();
    }

    // ================================================================================
    // 最小闭环：生产 → Broker → 消费者 → 库存/流水/状态 三方一致
    // ================================================================================

    @Test
    @DisplayName("真 MQ + 真 MySQL：发一条扣减消息 → 库存减了 + 流水写了 + 状态对了（0 差异）")
    public void testDeductE2E_oneMessage_deductsStockWritesLogAndAdvancesStatus() throws Exception {
        // ---------- 阶段 1：造数（真库，事务外提交，确保消费者在另一个线程能看到） ----------
        long requisitionId = insertSubmittedRequisition();
        insertStock(INITIAL_STOCK);
        assertQty(INITIAL_STOCK, queryAvailableQty(), "造数后期初库存");
        assertEquals(0, countDeductLogs(), "造数后不应有扣减流水");

        // ---------- 阶段 2：发一条**真**事务消息（与生产同一个入口） ----------
        sendTransactionMessage(buildMessage(requisitionId));

        // ---------- 阶段 3：轮询真库，等消费者完成（最多 30 秒） ----------
        waitUntil("消费者把库存扣到 " + INITIAL_STOCK.subtract(DEDUCT_QTY),
                () -> queryAvailableQty().compareTo(INITIAL_STOCK.subtract(DEDUCT_QTY)) == 0);

        // ---------- 阶段 4：三断言 ----------
        // a) 库存真的减了 30（DB，不是 Redis）
        assertQty(INITIAL_STOCK.subtract(DEDUCT_QTY), queryAvailableQty(), "DB 可用库存必须被真扣 30");

        // b) 流水恰好 1 条，口径正确
        assertEquals(1, countDeductLogs(), "一条消息只应产生 1 条扣减流水（多了就是重复扣，少了就是漏扣）");
        assertLogFields();

        // c) 单据状态推进到已扣减(2)
        waitUntil("单据状态推进到已扣减(2)", () -> {
            RequisitionDO current = requisitionMapper.selectById(requisitionId);
            return current != null && Integer.valueOf(2).equals(current.getStatus());
        });
        assertEquals(2, requisitionMapper.selectById(requisitionId).getStatus(), "单据必须是已扣减(2)");

        // d) 账平：期初 + Σ流水 == 期末可用量
        BigDecimal sum = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM bc_stock_log WHERE project_id = ? AND material_id = ?"
                        + " AND biz_type = 2 AND deleted = 0",
                BigDecimal.class, PROJECT_ID, materialId);
        assertNotNull(sum);
        assertEquals(0, INITIAL_STOCK.add(sum).compareTo(queryAvailableQty()),
                "账不平：期初 " + INITIAL_STOCK + " + Σ流水 " + sum + " ≠ 可用量 " + queryAvailableQty());

        // e) 三方一致的三个数字（本用例只有 1 单，所以都应该是 1 / 30）
        assertEquals(1, countDeductedRequisitions(), "已扣减单据数");
        assertEquals(1, countDeductLogs(), "扣减流水条数");
        assertQty(DEDUCT_QTY, INITIAL_STOCK.subtract(queryAvailableQty()), "库存扣减总量");
    }

    // ================================================================================
    // 幂等：同一条扣减消息**再投一次**（模拟客户端超时重试 / ACK 丢失）→ 不得重复扣
    // ================================================================================

    @Test
    @DisplayName("真 MQ + 真 MySQL：同一 reqNo 再投一条 → 幂等不重复扣（库存与流水都不变）")
    public void testDeductE2E_duplicateMessage_isIdempotent() throws Exception {
        long requisitionId = insertSubmittedRequisition();
        insertStock(INITIAL_STOCK);

        // 第一条：走事务消息（本地事务把单据推到已提交(1)，然后消费者扣减 → 已扣减(2)）
        sendTransactionMessage(buildMessage(requisitionId));
        waitUntil("第一条消息被消费完", () -> countDeductLogs() == 1);
        BigDecimal afterFirst = queryAvailableQty();
        assertQty(INITIAL_STOCK.subtract(DEDUCT_QTY), afterFirst, "第一条消息扣减后库存");

        // 第二条：**直接发普通消息**，绕过事务消息的本地事务状态机，
        // 模拟"同一条扣减消息被 MQ 重投 / 客户端重发"的极端情形。
        // 此时单据状态已是 2 且流水齐全 → 消费者应判幂等并 ACK（不抛错）。
        rocketMQTemplate.syncSend(DESTINATION, MessageBuilder.withPayload(buildMessage(requisitionId)).build());
        Thread.sleep(3000L);

        assertQty(afterFirst, queryAvailableQty(), "重复消息不得再扣库存");
        assertEquals(1, countDeductLogs(), "重复消息不得再写流水");
        assertEquals(2, requisitionMapper.selectById(requisitionId).getStatus(), "单据仍是已扣减(2)");
    }


    // ================================================================================
    // 造数 / 断言 helper
    // ================================================================================

    private RequisitionDeductMessage buildMessage(long requisitionId) {
        return RequisitionDeductMessage.builder()
                .reqNo(reqNo).requisitionId(requisitionId).projectId(PROJECT_ID).operator("e2e")
                .items(List.of(RequisitionDeductMessage.Item.builder()
                        .materialId(materialId).quantity(DEDUCT_QTY).build()))
                .build();
    }

    private void sendTransactionMessage(RequisitionDeductMessage message) {
        // 生产者带租户上下文：基座 TenantRocketMQSendMessageHook 会把它写进消息 userProperty，
        // 消费者侧再据此恢复 —— 这条链路本身就是"消费线程有租户上下文"的证据链起点
        TenantContextHolder.setTenantId(TENANT_ID);
        org.apache.rocketmq.client.producer.TransactionSendResult result =
                rocketMQTemplate.sendMessageInTransaction(DESTINATION, MessageBuilder.withPayload(message).build(), reqNo);
        // 把发送结果打出来：事务消息"看起来发出去了"和"真的 COMMIT 了"是两件事，
        // 这是本类最容易误判的一步（W6-P5 实证：SendStatus OK 但本地事务 ROLLBACK 时消息被丢弃）
        System.out.println("[deduct-e2e] 事务消息发送结果：sendStatus=" + (result == null ? null : result.getSendStatus())
                + " localTxState=" + (result == null ? null : result.getLocalTransactionState())
                + " msgId=" + (result == null ? null : result.getMsgId())
                + " transactionId=" + (result == null ? null : result.getTransactionId()));
        assertNotNull(result, "事务消息发送结果不能为空");
    }

    private long insertSubmittedRequisition() {
        jdbcTemplate.update("INSERT INTO bc_requisition"
                        + " (req_no, project_id, applicant_user_id, status, approval_status,"
                        + "  tenant_id, creator, create_time, updater, update_time, deleted)"
                        + " VALUES (?, ?, ?, 1, -1, ?, 'e2e', NOW(), 'e2e', NOW(), b'0')",
                reqNo, PROJECT_ID, 100L, TENANT_ID);
        Long id = jdbcTemplate.queryForObject("SELECT id FROM bc_requisition WHERE req_no = ?", Long.class, reqNo);
        assertNotNull(id);
        jdbcTemplate.update("INSERT INTO bc_requisition_item"
                        + " (requisition_id, material_id, quantity, returned_qty,"
                        + "  tenant_id, creator, create_time, updater, update_time, deleted)"
                        + " VALUES (?, ?, ?, 0, ?, 'e2e', NOW(), 'e2e', NOW(), b'0')",
                id, materialId, DEDUCT_QTY, TENANT_ID);
        return id;
    }

    private void insertStock(BigDecimal quantity) {
        jdbcTemplate.update("INSERT INTO bc_material_stock"
                        + " (project_id, material_id, available_qty, locked_qty, version,"
                        + "  tenant_id, creator, create_time, updater, update_time, deleted)"
                        + " VALUES (?, ?, ?, 0, 0, ?, 'e2e', NOW(), 'e2e', NOW(), b'0')",
                PROJECT_ID, materialId, quantity, TENANT_ID);
    }

    private BigDecimal queryAvailableQty() {
        return jdbcTemplate.queryForObject("SELECT available_qty FROM bc_material_stock"
                + " WHERE project_id = ? AND material_id = ?", BigDecimal.class, PROJECT_ID, materialId);
    }

    private int countDeductLogs() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(1) FROM bc_stock_log"
                        + " WHERE project_id = ? AND material_id = ? AND biz_type = 2 AND deleted = 0",
                Integer.class, PROJECT_ID, materialId);
        return count == null ? 0 : count;
    }

    private int countDeductedRequisitions() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(1) FROM bc_requisition"
                + " WHERE project_id = ? AND req_no = ? AND status = 2", Integer.class, PROJECT_ID, reqNo);
        return count == null ? 0 : count;
    }

    private void assertLogFields() {
        jdbcTemplate.query("SELECT quantity, balance_after, biz_no FROM bc_stock_log"
                + " WHERE project_id = ? AND material_id = ? AND deleted = 0", rs -> {
            assertEquals(0, DEDUCT_QTY.negate().compareTo(rs.getBigDecimal("quantity")),
                    "流水 quantity 必须是 -30（申领扣减记负数）");
            assertEquals(0, INITIAL_STOCK.subtract(DEDUCT_QTY).compareTo(rs.getBigDecimal("balance_after")),
                    "流水 balance_after 必须是扣减后余额 70");
            assertEquals(reqNo, rs.getString("biz_no"), "流水 biz_no 必须是申领单号（对账追溯键）");
        }, PROJECT_ID, materialId);
    }

    /**
     * 轮询等待：消费是异步的，测试必须"等到事实发生"再断言，而不是 Thread.sleep 撞运气
     */
    private void waitUntil(String description, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("等待超时（" + WAIT_TIMEOUT_MILLIS + "ms）：" + description
                + "；当前库存=" + queryAvailableQty() + " 流水条数=" + countDeductLogs());
    }

    private static void assertQty(BigDecimal expected, BigDecimal actual, String message) {
        assertEquals(0, expected.compareTo(actual), message + "（期望 " + expected + "，实际 " + actual + "）");
    }

    // ================================================================================
    // 探活（lessons L3-16：同时兼容 -D 与 cmd set）
    // ================================================================================

    static String env(String key, String defaultValue) {
        String value = System.getProperty(key, System.getenv(key));
        return value == null || value.isEmpty() ? defaultValue : value;
    }

    static boolean infrastructureAvailable() {
        if (!mysqlAvailable()) {
            return false;
        }
        String nameServer = env("BC_TEST_ROCKETMQ_NAME_SERVER", "127.0.0.1:9876");
        String[] hostPort = nameServer.split(":");
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(hostPort[0], Integer.parseInt(hostPort[1])), 2000);
            return true;
        } catch (Exception e) {
            System.out.println("[deduct-e2e] 跳过：连不上 RocketMQ NameServer（" + nameServer + "）：" + e.getMessage());
            return false;
        }
    }

    static boolean mysqlAvailable() {
        String url = "jdbc:mysql://" + HOST + ":" + PORT + "/" + DATABASE
                + "?useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true";
        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.tables"
                             + " WHERE table_schema = '" + DATABASE + "'"
                             + " AND table_name IN ('bc_requisition', 'bc_requisition_item',"
                             + " 'bc_material_stock', 'bc_stock_log')")) {
            rs.next();
            int count = rs.getInt(1);
            if (count != 4) {
                System.out.println("[deduct-e2e] 跳过：业务表不齐（应有 4 张，实际 " + count + "）");
                return false;
            }
            return true;
        } catch (Exception e) {
            System.out.println("[deduct-e2e] 跳过：连不上 MySQL（" + HOST + ":" + PORT + "）：" + e.getMessage());
            return false;
        }
    }

    /**
     * 探活自检：避免"整类 skip 了却没人知道"（lessons L3-16 的要求）
     */
    @Test
    @DisplayName("探活自检：MySQL 与 RocketMQ 均可用（本类没有 skip）")
    public void testInfrastructure_available() {
        assertTrue(true);
    }

}
