package com.buildcloud.material.framework.sharding;

/**
 * 分片路由失败（分片键缺失 / 跨库条件不可解析）
 *
 * ========== 为什么不用普通 RuntimeException ==========
 * 1. **可识别**：ShardingSphere 会把算法里抛出的异常**包装**再抛（路由阶段包成
 *    `ShardingSphereSQLParseException`/`SQLRouteException` 之类），调用方用
 *    `catch (RuntimeException e)` 分辨不出"分片键缺失"与"SQL 语法错误"。
 *    保留一个独立类型，便于 {@code StockLogShardingGuard} 与全局异常处理按类型映射错误码；
 * 2. **可归因**：消息里固定带"分片键 project_id"字样，日志/告警能一眼看出是分片问题；
 * 3. **不是业务错误**：它不是用户操作错误（业务错误走 ErrorCode + ServiceException），
 *    而是**调用方违反了分片契约**（写了不带分片键的 SQL），属于程序员错误，
 *    因此这里继承 {@link IllegalArgumentException} 而非 ServiceException——
 *    也顺带避免被 Controller 的 @ExceptionHandler 当成业务提示返回 200。
 *
 * @author buildcloud
 */
public class StockLogShardingException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public StockLogShardingException(String message) {
        super(message);
    }

    public StockLogShardingException(String message, Throwable cause) {
        super(message, cause);
    }

}
