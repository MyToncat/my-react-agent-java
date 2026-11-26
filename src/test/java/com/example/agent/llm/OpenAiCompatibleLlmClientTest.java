package com.example.agent.llm;

import com.example.agent.agent.AgentConfig;
import com.example.agent.agent.AgentStreamListener;
import com.example.agent.agent.ReActAgent;
import com.example.agent.model.AgentResult;
import com.example.agent.tool.BuiltinTools;
import com.example.agent.tool.Tool;
import com.example.agent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OpenAiCompatibleLlmClient} 与 {@link ReActAgent} 的同步及 SSE 流式闭环测试。
 */
class OpenAiCompatibleLlmClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private final List<String> capturedRequests = new ArrayList<>();
    private final List<String> capturedAuthHeaders = new ArrayList<>();

    /** 启动本地模拟 HTTP Server 并清空请求捕获缓冲 */
    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        baseUrl = "http://127.0.0.1:" + port;
        capturedRequests.clear();
        capturedAuthHeaders.clear();
    }

    /** 停止本地模拟 HTTP Server 释放端口 */
    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** 验证同步模式下从工具调用到最终答复的完整两步 ReAct 闭环与协议字段序列化 */
    @Test
    void testEndToEndReActLoopWithOpenAiCompatibleEndpoint() throws Exception {
        AtomicInteger turn = new AtomicInteger(0);
        server.createContext("/chat/completions", exchange -> {
            recordRequest(exchange);
            int currentTurn = turn.incrementAndGet();
            String body;
            if (currentTurn == 1) {
                body = """
                    {
                      "id": "chatcmpl-1",
                      "choices": [
                        {
                          "index": 0,
                          "message": {
                            "role": "assistant",
                            "content": "我需要先调用加法工具计算 18 + 24。",
                            "tool_calls": [
                              {
                                "id": "call_add_1",
                                "type": "function",
                                "function": {
                                  "name": "add",
                                  "arguments": "{\\"a\\": 18, \\"b\\": 24}"
                                }
                              }
                            ]
                          }
                        }
                      ]
                    }
                    """;
            } else {
                body = """
                    {
                      "id": "chatcmpl-2",
                      "choices": [
                        {
                          "index": 0,
                          "message": {
                            "role": "assistant",
                            "content": "计算结果为 42。"
                          }
                        }
                      ]
                    }
                    """;
            }
            sendJson(exchange, 200, body);
        });
        server.start();

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool() {
            @Override
            public String name() {
                return "add";
            }

            @Override
            public String description() {
                return "Add two integers";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Map.of(
                    "type", "object",
                    "properties", Map.of(
                        "a", Map.of("type", "integer"),
                        "b", Map.of("type", "integer")
                    ),
                    "required", List.of("a", "b")
                );
            }

            @Override
            public String execute(Map<String, Object> arguments) {
                int a = ((Number) arguments.get("a")).intValue();
                int b = ((Number) arguments.get("b")).intValue();
                return String.valueOf(a + b);
            }
        });

        LlmConfig config = new LlmConfig(baseUrl, "sk-test-key", "deepseek-flash", 0.2, Duration.ofSeconds(10));
        OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(config);
        ReActAgent agent = new ReActAgent(client, registry, AgentConfig.defaults());

        AgentResult result = agent.run("18 + 24 等于多少？");

        assertTrue(result.success());
        assertEquals(2, result.stepsUsed());
        assertEquals("计算结果为 42。", result.finalAnswer());
        assertEquals(2, capturedRequests.size());
        assertEquals("Bearer sk-test-key", capturedAuthHeaders.get(0));

        JsonNode secondReq = MAPPER.readTree(capturedRequests.get(1));
        assertEquals("deepseek-flash", secondReq.get("model").asText());
        JsonNode msgs = secondReq.get("messages");
        assertEquals(4, msgs.size());
        assertEquals("assistant", msgs.get(2).get("role").asText());
        assertEquals("call_add_1", msgs.get(2).get("tool_calls").get(0).get("id").asText());
        assertEquals("tool", msgs.get(3).get("role").asText());
        assertEquals("call_add_1", msgs.get(3).get("tool_call_id").asText());
        assertEquals("42", msgs.get(3).get("content").asText());
    }

    /** 验证 SSE 流式模式下思考片段、tool_calls 参数分片聚合与正文增量回调 */
    @Test
    void testStreamingSseWithIncrementalToolCallsAndContentTokens() throws Exception {
        AtomicInteger turn = new AtomicInteger(0);
        server.createContext("/chat/completions", exchange -> {
            recordRequest(exchange);
            int currentTurn = turn.incrementAndGet();
            String sseBody;
            if (currentTurn == 1) {
                // 模拟思考过程与 tool_calls 参数分片流式下发
                sseBody = """
                    data: {"choices":[{"delta":{"reasoning_content":"先算 "}}]}

                    data: {"choices":[{"delta":{"reasoning_content":"15 * 6"}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_sse_1","type":"function","function":{"name":"multiply","arguments":"{\\"a\\":"}}]}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":" 15, \\"b\\": 6}"}}]}}]}

                    data: [DONE]

                    """;
            } else {
                // 模拟最终答案逐片段流式输出
                sseBody = """
                    data: {"choices":[{"delta":{"content":"结果"}}]}

                    data: {"choices":[{"delta":{"content":"是 90"}}]}

                    data: {"choices":[{"delta":{"content":"。"}}],"usage":{"total_tokens":128}}

                    data: [DONE]

                    """;
            }
            sendSse(exchange, sseBody);
        });
        server.start();

        LlmConfig config = new LlmConfig(baseUrl, "sk-sse-key", "deepseek-flash", 0.2, Duration.ofSeconds(10), true);
        OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(config);
        ReActAgent agent = new ReActAgent(client, BuiltinTools.createDefaultRegistry(), AgentConfig.defaults());

        List<String> reasoningChunks = new ArrayList<>();
        List<String> contentChunks = new ArrayList<>();
        List<String> toolEvents = new ArrayList<>();

        AgentResult result = agent.runStream("15 乘以 6", new AgentStreamListener() {
            @Override
            public void onReasoningToken(String token) {
                reasoningChunks.add(token);
            }

            @Override
            public void onContentToken(String token) {
                contentChunks.add(token);
            }

            @Override
            public void onToolResult(int step, com.example.agent.model.ToolCall toolCall, String observation, long elapsedMs) {
                toolEvents.add(toolCall.name() + "=" + observation);
            }
        });

        assertTrue(result.success());
        assertEquals(2, result.stepsUsed());
        assertEquals("结果是 90。", result.finalAnswer());
        assertEquals(List.of("先算 ", "15 * 6"), reasoningChunks);
        assertEquals(List.of("结果", "是 90", "。"), contentChunks);
        assertEquals(List.of("multiply=90"), toolEvents);

        JsonNode firstReq = MAPPER.readTree(capturedRequests.get(0));
        assertTrue(firstReq.get("stream").asBoolean());
    }

    /** 验证非 2xx HTTP 状态码会封装为包含状态码与响应体的 LlmException */
    @Test
    void testHttpErrorThrowsLlmExceptionWithStatusCode() {
        server.createContext("/chat/completions", exchange -> {
            recordRequest(exchange);
            sendJson(exchange, 401, "{\"error\":{\"message\":\"Invalid API key\"}}");
        });
        server.start();

        LlmConfig config = new LlmConfig(baseUrl, "bad-key", "deepseek-flash", 0.2, Duration.ofSeconds(5));
        OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(config);
        ReActAgent agent = new ReActAgent(client, new ToolRegistry(), AgentConfig.defaults());

        LlmException ex = assertThrows(LlmException.class, () -> agent.run("Hello"));
        assertEquals(401, ex.getStatusCode());
        assertTrue(ex.getResponseBody().contains("Invalid API key"));
    }

    /** 验证根路径、带 /v1 路径及完整端点路径三种 baseUrl 的规范化拼接 */
    @Test
    void testEndpointResolutionSupportsBaseUrlWithOrWithoutV1() {
        LlmConfig root = new LlmConfig("https://api.deepseek.com/", "k", "deepseek-flash", 0.2, Duration.ofSeconds(10));
        assertEquals("https://api.deepseek.com/chat/completions", root.chatCompletionsEndpoint());

        LlmConfig withV1 = new LlmConfig("https://api.deepseek.com/v1/", "k", "deepseek-flash", 0.2, Duration.ofSeconds(10));
        assertEquals("https://api.deepseek.com/v1/chat/completions", withV1.chatCompletionsEndpoint());

        LlmConfig full = new LlmConfig("https://api.deepseek.com/chat/completions", "k", "deepseek-flash", 0.2, Duration.ofSeconds(10));
        assertEquals("https://api.deepseek.com/chat/completions", full.chatCompletionsEndpoint());
    }

    /** 记录服务端收到的 Authorization 请求头与原始 JSON 请求体用于断言 */
    private void recordRequest(HttpExchange exchange) throws IOException {
        capturedAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
        String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        capturedRequests.add(reqBody);
    }

    /** 发送 UTF-8 JSON 模拟响应 */
    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** 发送 UTF-8 text/event-stream SSE 模拟响应 */
    private static void sendSse(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=UTF-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
