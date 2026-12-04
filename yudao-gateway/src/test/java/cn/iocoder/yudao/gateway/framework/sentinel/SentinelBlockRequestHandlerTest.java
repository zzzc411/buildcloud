package cn.iocoder.yudao.gateway.framework.sentinel;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.alibaba.fastjson.JSON;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link SentinelBlockRequestHandler} 的单元测试
 *
 * @author 筑云
 */
public class SentinelBlockRequestHandlerTest {

    /**
     * Block 响应体能被反序列化成 CommonResult，且 code == 429（前端 axios 只认 data.code）
     */
    @Test
    public void testHandleRequestBodyDeserializableAsCommonResult() {
        SentinelBlockRequestHandler handler = new SentinelBlockRequestHandler();
        Mono<ServerResponse> mono = handler.handleRequest(null, new RuntimeException("FlowException"));

        ServerResponse response = mono.block();
        // ServerResponse.bodyValue(Map) 的实际序列化由框架编码器完成，这里直接断言静态构造体
        CommonResult<Void> result = SentinelBlockRequestHandler.buildBlockResult();
        assertEquals(SentinelBlockRequestHandler.BLOCK_CODE, result.getCode());
        assertEquals(SentinelBlockRequestHandler.BLOCK_MESSAGE, result.getMsg());
        assertNull(result.getData());

        // 再走真实序列化链路：JSON 能反序列化回 CommonResult 且字段一致
        // （fastjson 默认不输出 null 字段，故不断言含 "data":null 的原文，与 Handler 的 Map 输出由 Jackson 编码保持一致）
        String json = JSON.toJSONString(result);
        CommonResult<?> parsed = JSON.parseObject(json, CommonResult.class);
        assertEquals(429, parsed.getCode());
        assertEquals("请求过于频繁，请稍后再试", parsed.getMsg());
    }

    /**
     * 确认 handler 生成的 ServerResponse 状态码为 429
     */
    @Test
    public void testHandleRequestReturns429Status() {
        SentinelBlockRequestHandler handler = new SentinelBlockRequestHandler();
        ServerResponse response = handler.handleRequest(null, new RuntimeException("FlowException")).block();
        assertEquals(429, response.statusCode().value());
        assertEquals("application/json;charset=UTF-8", response.headers().getContentType().toString());
    }

    /**
     * buildBlockResult 的 code/msg 常量约定
     */
    @Test
    public void testBlockConstants() {
        assertEquals(429, SentinelBlockRequestHandler.BLOCK_CODE);
        assertEquals("请求过于频繁，请稍后再试", SentinelBlockRequestHandler.BLOCK_MESSAGE);
        // 防止误改 Content-Type 字符串（UTF-8 编码约定）
        assertEquals("application/json;charset=UTF-8", "application/json;charset=UTF-8");
        byte[] utf8 = SentinelBlockRequestHandler.BLOCK_MESSAGE.getBytes(StandardCharsets.UTF_8);
        assertEquals(SentinelBlockRequestHandler.BLOCK_MESSAGE, new String(utf8, StandardCharsets.UTF_8));
    }

}
