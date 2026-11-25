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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentLogger} 与全链路输入输出日志记录集成测试。
 */
class AgentLoggerTest {

    @Test
    void testLogFileCreatedWithTimestampAndRecordsFullInputOutputWithoutLeakingApiKey(@TempDir Path tempDir)
        throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger turn = new AtomicInteger(0);
        server.createContext("/chat/completions", exchange -> {
            int step = turn.incrementAndGet();
            String resp = step == 1
                ? """
                  {
                    "choices": [{
                      "message": {
                        "role": "assistant",
                        "content": "计算 6 * 7",
                        "tool_calls": [{
                          "id": "call_mul_1",
                          "type": "function",
                          "function": {"name": "multiply", "arguments": "{\\"a\\": 6, \\"b\\": 7}"}
                        }]
                      }
                    }]
                  }
                  """
                : """
                  {
                    "choices": [{
                      "message": {
                        "role": "assistant",
                        "content": "6 乘以 7 等于 42。"
                      }
                    }]
                  }
                  """;
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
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
            assertTrue(logFile.getFileName().toString().matches("react-agent-\\d{8}_\\d{6}\\.log"));

            LlmConfig config = new LlmConfig(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "sk-super-secret-token-12345",
                "deepseek-flash",
                0.2,
                Duration.ofSeconds(5)
            );
            OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(config, logger);
            ReActAgent agent = new ReActAgent(client, BuiltinTools.createDefaultRegistry(), AgentConfig.defaults(), logger);

            String input = "6 乘以 7 等于多少？\n/exit\n";
            ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
            PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

            new InteractiveChatConsole(agent, in, out, StandardCharsets.UTF_8, true, logger).start();
        } finally {
            server.stop(0);
        }

        assertTrue(Files.isRegularFile(logFile));
        String logContent = Files.readString(logFile, StandardCharsets.UTF_8);

        // 验证关键时间戳与全链路输入输出事件均已落盘
        assertTrue(logContent.contains("[USER_INPUT        ] 6 乘以 7 等于多少？"));
        assertTrue(logContent.contains("[REACT_START       ]"));
        assertTrue(logContent.contains("[LLM_HTTP_REQUEST  ]"));
        assertTrue(logContent.contains("[LLM_HTTP_RESPONSE ]"));
        assertTrue(logContent.contains("[TOOL_INPUT        ]"));
        assertTrue(logContent.contains("[TOOL_OUTPUT       ]"));
        assertTrue(logContent.contains("observation=42"));
        assertTrue(logContent.contains("[AGENT_OUTPUT      ]"));
        assertTrue(logContent.contains("6 乘以 7 等于 42。"));
        // 严格校验 API Key 不会泄露到日志文件中
        assertFalse(logContent.contains("sk-super-secret-token-12345"));
    }
}
