package com.example.agent.llm;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LlmConfig} 配置文件加载与优先级覆盖单元测试。
 */
class LlmConfigTest {

    /** 验证系统环境变量优先级高于 .env 配置文件 */
    @Test
    void testSystemEnvOverridesDotEnvValues() {
        Map<String, String> primaryEnv = Map.of(
            "DEEPSEEK_MODEL", "deepseek-chat"
        );
        Map<String, String> dotEnv = Map.of(
            "DEEPSEEK_API_KEY", "sk-from-dotenv",
            "DEEPSEEK_MODEL", "deepseek-flash",
            "DEEPSEEK_BASE_URL", "https://custom.gateway/v1",
            "LLM_TEMPERATURE", "0.5",
            "LLM_TIMEOUT_SECONDS", "30"
        );

        Optional<LlmConfig> result = LlmConfig.fromSources(primaryEnv, dotEnv, "deepseek-flash");

        assertTrue(result.isPresent());
        LlmConfig config = result.get();
        assertEquals("sk-from-dotenv", config.apiKey());
        // 系统环境变量应优先覆盖 .env 中的 DEEPSEEK_MODEL
        assertEquals("deepseek-chat", config.model());
        assertEquals("https://custom.gateway/v1/chat/completions", config.chatCompletionsEndpoint());
        assertEquals(0.5, config.temperature());
        assertEquals(Duration.ofSeconds(30), config.timeout());
    }

    /** 验证从显式指定的 .env 文件路径加载配置 */
    @Test
    void testLoadFromExplicitEnvFile(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, """
            LLM_API_KEY=sk-file-token
            LLM_MODEL=deepseek-flash
            LLM_BASE_URL=https://api.deepseek.com
            """, StandardCharsets.UTF_8);

        LlmConfig config = LlmConfig.load(envFile, "fallback-model");

        assertEquals("sk-file-token", config.apiKey());
        assertEquals("deepseek-flash", config.model());
        assertEquals("https://api.deepseek.com/chat/completions", config.chatCompletionsEndpoint());
    }

    /** 验证非法数值配置项会抛出包含环境变量名的明确参数异常 */
    @Test
    void testInvalidNumericPropertyThrowsClearException() {
        Map<String, String> dotEnv = Map.of(
            "DEEPSEEK_API_KEY", "sk-test",
            "LLM_TEMPERATURE", "not-a-number"
        );

        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> LlmConfig.fromSources(Map.of(), dotEnv, "deepseek-flash")
        );
        assertTrue(ex.getMessage().contains("LLM_TEMPERATURE"));
    }
}
