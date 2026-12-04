package cn.iocoder.yudao.gateway.framework.sentinel;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebExchange;

import com.alibaba.csp.sentinel.adapter.gateway.sc.callback.BlockRequestHandler;

import reactor.core.publisher.Mono;

/**
 * Sentinel 网关限流的统一响应处理器
 *
 * 覆盖默认的 {@link com.alibaba.csp.sentinel.adapter.gateway.sc.callback.DefaultBlockRequestHandler}（返回纯文本 429），
 * 改为返回统一响应体 {@link CommonResult}：前端 axios 拦截器（service.ts）只认 data.code，
 * 纯文本会被当成网络异常（见 ADR-008 决策 5）。
 *
 * @author 筑云
 */
public class SentinelBlockRequestHandler implements BlockRequestHandler {

    /**
     * 限流错误码：429 Too Many Requests
     */
    public static final int BLOCK_CODE = 429;

    /**
     * 限流提示语
     */
    public static final String BLOCK_MESSAGE = "请求过于频繁，请稍后再试";

    @Override
    public Mono<ServerResponse> handleRequest(ServerWebExchange exchange, Throwable throwable) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", BLOCK_CODE);
        body.put("data", null);
        body.put("msg", BLOCK_MESSAGE);
        // 注意：body 是 Map 而非 JSON 字符串，由 Jackson 编码器序列化；
        // 若直接传字符串会被二次编码成 JSON 字符串字面量（带引号），前端无法解析
        return ServerResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .bodyValue(body);
    }

    /**
     * 构造统一的限流响应体（供单测复用断言）
     *
     * @return CommonResult 对象，code == 429
     */
    public static CommonResult<Void> buildBlockResult() {
        return CommonResult.error(BLOCK_CODE, BLOCK_MESSAGE);
    }

}
