package com.example.agent.log;

import com.example.agent.agent.AgentConfig;
import com.example.agent.agent.ReActAgent;
import com.example.agent.cli.InteractiveChatConsole;
import com.example.agent.llm.LlmConfig;
import com.example.agent.llm.OpenAiCompatibleLlmClient;
import com.example.agent.tool.BuiltinTools;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentLogger} 追加写入、UTF-8 编码、ReAct 执行过程与原生 HTTP 请求响应格式化日志集成测试。
 */
class AgentLoggerTest {

    /** 验证同步执行阶段的结构化业务日志、原生 HTTP 请求/响应日志、噪声过滤及密钥脱敏 */
    @Test
    void testFormattedExecutionAndRawNetworkLogsWithoutNoise(@TempDir Path tempDir)
        throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger turn = new AtomicInteger(0);
        server.createContext("/chat/completions", exchange -> {
            int step = turn.incrementAndGet();
            String resp = step == 1
                ? """
                  {
                    "id": "chatcmpl-step1",
                    "object": "chat.completion",
                    "model": "deepseek-flash",
                    "choices": [{
                      "index": 0,
                      "finish_reason": "tool_calls",
                      "message": {
                        "role": "assistant",
                        "content": "计算 6 * 7",
                        "tool_calls": [{
                          "id": "call_mul_1",
                          "type": "function",
                          "function": {"name": "multiply", "arguments": "{\\"a\\": 6, \\"b\\": 7}"}
                        }]
                      }
                    }],
                    "usage": {
                      "prompt_tokens": 120,
                      "completion_tokens": 25,
                      "total_tokens": 145
                    },
                    "system_fingerprint": "fp_raw_001"
                  }
                  """
                : """
                  {
                    "id": "chatcmpl-step2",
                    "object": "chat.completion",
                    "model": "deepseek-flash",
                    "choices": [{
                      "index": 0,
                      "finish_reason": "stop",
                      "message": {
                        "role": "assistant",
                        "content": "6 乘以 7 等于 42。"
                      }
                    }],
                    "usage": {
                      "prompt_tokens": 160,
                      "completion_tokens": 18,
                      "total_tokens": 178
                    }
                  }
                  """;
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
            exchange.getResponseHeaders().add("X-Request-Id", "req-raw-" + step);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        Path logFile;
        try (AgentLogger logger = AgentLogger.createInDirectory(tempDir)) {
            logFile = logger.logFile();
            assertNotNull(logFile);
            assertEquals("react-agent.log", logFile.getFileName().toString());

            LlmConfig config = new LlmConfig(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "sk-super-secret-token-12345",
                "deepseek-flash",
                0.2,
                Duration.ofSeconds(5),
                false
            );
            OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(config, logger);
            ReActAgent agent = new ReActAgent(client, BuiltinTools.createDefaultRegistry(), AgentConfig.defaults(), logger);

            String input = "/help\n6 乘以 7 等于多少？\n/exit\n";
            ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
            PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

            new InteractiveChatConsole(agent, in, out, StandardCharsets.UTF_8, true, false, logger).start();
        } finally {
            server.stop(0);
        }

        assertTrue(Files.isRegularFile(logFile));
        String logContent = Files.readString(logFile, StandardCharsets.UTF_8);

        // 1. 清晰展示 Agent 执行过程
        assertTrue(logContent.contains("[USER_INPUT] 6 乘以 7 等于多少？"));
        assertTrue(logContent.contains("[AGENT_STEP] Step 1/10 | phase=REASON | mode=sync"));
        assertTrue(logContent.contains("[AGENT_STEP] Step 2/10 | phase=REASON | mode=sync"));
        assertTrue(logContent.contains("[TOOL_CALL]"));
        assertTrue(logContent.contains("Tool       : multiply (id=call_mul_1)"));
        assertTrue(logContent.contains("Observation: 42"));
        assertTrue(logContent.contains("[AGENT_OUTPUT]"));
        assertTrue(logContent.contains("Status : SUCCESS (steps=2"));
        assertTrue(logContent.contains("Answer : 6 乘以 7 等于 42。"));

        // 2. 格式化输出原生 HTTP 请求与原生 HTTP 响应（包含完整请求体与完整响应体）
        assertTrue(logContent.contains("[LLM_REQUEST]"));
        assertTrue(logContent.contains("URL    : POST http://127.0.0.1:"));
        assertTrue(logContent.contains("Authorization: Bearer sk-****2345"));
        assertTrue(logContent.contains("\"model\": \"deepseek-flash\""));
        assertTrue(logContent.contains("\"temperature\": 0.2"));
        assertTrue(logContent.contains("\"stream\": false"));
        assertTrue(logContent.contains("\"tools\": ["));
        assertTrue(logContent.contains("\"tool_choice\": \"auto\""));
        assertTrue(logContent.contains("[LLM_RESPONSE]"));
        assertTrue(logContent.contains("Status : HTTP 200"));
        assertTrue(logContent.contains("x-request-id: req-raw-1"));
        assertTrue(logContent.contains("\"object\": \"chat.completion\""));
        assertTrue(logContent.contains("\"system_fingerprint\": \"fp_raw_001\""));
        assertTrue(logContent.contains("\"finish_reason\": \"tool_calls\""));
        assertTrue(logContent.contains("\"total_tokens\": 145"));

        // 3. 去除干扰噪声日志
        assertFalse(logContent.contains("SESSION_START"));
        assertFalse(logContent.contains("SESSION_END"));
        assertFalse(logContent.contains("COMMAND_OUTPUT"));
        assertFalse(logContent.contains("/help"));
        assertFalse(logContent.contains("LLM_DECISION"));

        // 4. 严格校验明文 API Key 不泄露
        assertFalse(logContent.contains("sk-super-secret-token-12345"));
    }

    /** 验证跨次运行以追加模式写入固定日志文件 react-agent.log，并完整保留流式原生 SSE 响应日志 */
    @Test
    void testAppendModeAcrossSessionsAndRawStreamingLogs(@TempDir Path tempDir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            String sse = """
                data: {"id":"chatcmpl-sse","model":"deepseek-flash","choices":[{"delta":{"reasoning_content":"直接回答"}}]}

                data: {"id":"chatcmpl-sse","model":"deepseek-flash","choices":[{"delta":{"content":"你好！"},"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":5,"total_tokens":25}}

                data: [DONE]

                """;
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=UTF-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        Path logFile;
        try {
            // 第一次运行写入日志
            try (AgentLogger firstRun = AgentLogger.createInDirectory(tempDir)) {
                logFile = firstRun.logFile();
                firstRun.info("USER_INPUT", "第一次运行记录");
            }

            // 第二次运行在同一文件以追加模式写入
            try (AgentLogger secondRun = AgentLogger.createInDirectory(tempDir)) {
                assertEquals(logFile, secondRun.logFile());
                LlmConfig config = new LlmConfig(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "sk-stream-secret-9876",
                    "deepseek-flash",
                    0.2,
                    Duration.ofSeconds(5),
                    true
                );
                OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(config, secondRun);
                ReActAgent agent = new ReActAgent(client, BuiltinTools.createDefaultRegistry(), AgentConfig.defaults(), secondRun);

                ByteArrayInputStream in = new ByteArrayInputStream("打个招呼\n/exit\n".getBytes(StandardCharsets.UTF_8));
                PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
                new InteractiveChatConsole(agent, in, out, StandardCharsets.UTF_8, true, true, secondRun).start();
            }
        } finally {
            server.stop(0);
        }

        String content = Files.readString(logFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("第一次运行记录"));
        assertTrue(content.contains("[USER_INPUT] 打个招呼"));
        assertTrue(content.contains("mode=stream"));
        assertTrue(content.contains("Accept: text/event-stream"));
        assertTrue(content.contains("\"stream\": true"));
        assertTrue(content.contains("content-type: text/event-stream; charset=UTF-8"));
        assertTrue(content.contains("data: {\"id\":\"chatcmpl-sse\",\"model\":\"deepseek-flash\""));
        assertTrue(content.contains("data: [DONE]"));
        assertFalse(content.contains("sk-stream-secret-9876"));
    }
}
