package com.example.agent.llm;

import com.example.agent.agent.AgentConfig;
import com.example.agent.agent.ReActAgent;
import com.example.agent.model.AgentResult;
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
 * {@link OpenAiCompatibleLlmClient} 与 {@link ReActAgent} 的本地 HTTP 闭环测试。
 * <p>通过 JDK 内置 {@link HttpServer} 模拟 DeepSeek / OpenAI Chat Completions 接口，
 * 验证请求体协议序列化、鉴权头、工具调用闭环及非 2xx 错误处理。</p>
 */
class OpenAiCompatibleLlmClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private final List<String> capturedRequests = new ArrayList<>();
    private final List<String> capturedAuthHeaders = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        baseUrl = "http://127.0.0.1:" + port;
        capturedRequests.clear();
        capturedAuthHeaders.clear();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void testEndToEndReActLoopWithOpenAiCompatibleEndpoint() throws Exception {
        AtomicInteger turn = new AtomicInteger(0);
        server.createContext("/chat/completions", exchange -> {
            recordRequest(exchange);
            int currentTurn = turn.incrementAndGet();
            String body;
            if (currentTurn == 1) {
                // 第 1 轮返回 tool_calls，触发 Agent 调用 add 工具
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
                // 第 2 轮返回最终答案（无 tool_calls）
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

        // 验证第 2 次请求已正确携带上一轮的 assistant(tool_calls) 与 tool(observation)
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

    @Test
    void testEndpointResolutionSupportsBaseUrlWithOrWithoutV1() {
        LlmConfig root = new LlmConfig("https://api.deepseek.com/", "k", "deepseek-flash", 0.2, Duration.ofSeconds(10));
        assertEquals("https://api.deepseek.com/chat/completions", root.chatCompletionsEndpoint());

        LlmConfig withV1 = new LlmConfig("https://api.deepseek.com/v1/", "k", "deepseek-flash", 0.2, Duration.ofSeconds(10));
        assertEquals("https://api.deepseek.com/v1/chat/completions", withV1.chatCompletionsEndpoint());

        LlmConfig full = new LlmConfig("https://api.deepseek.com/chat/completions", "k", "deepseek-flash", 0.2, Duration.ofSeconds(10));
        assertEquals("https://api.deepseek.com/chat/completions", full.chatCompletionsEndpoint());
    }

    private void recordRequest(HttpExchange exchange) throws IOException {
        capturedAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
        String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        capturedRequests.add(reqBody);
    }

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
