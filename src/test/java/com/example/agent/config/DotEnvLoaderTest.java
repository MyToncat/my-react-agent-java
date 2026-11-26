package com.example.agent.config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DotEnvLoader} 单元测试，覆盖注释、引号、转义、等号嵌套及不存在文件等边界场景。
 */
class DotEnvLoaderTest {

    /** 验证 .env 语法解析：BOM、注释、export 前缀、单双引号、转义与行尾注释剥离 */
    @Test
    void testParseDotEnvSyntaxAndQuotes(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve(".env");
        // 包含 UTF-8 BOM、空行、注释、export 前缀、引号包裹、行尾注释及含 '=' 的 Token
        String content = "\uFEFF" + """
            # 这是一条注释
            
            export DEEPSEEK_API_KEY="sk-abc=123=="
            DEEPSEEK_MODEL=deepseek-flash # 行尾注释应被剥离
            DEEPSEEK_BASE_URL='https://api.deepseek.com/#keep'
            MULTILINE_NOTE="line1\\nline2"
            EMPTY_VALUE=
            """;
        Files.writeString(envFile, content, StandardCharsets.UTF_8);

        Map<String, String> values = DotEnvLoader.load(envFile);

        assertEquals("sk-abc=123==", values.get("DEEPSEEK_API_KEY"));
        assertEquals("deepseek-flash", values.get("DEEPSEEK_MODEL"));
        assertEquals("https://api.deepseek.com/#keep", values.get("DEEPSEEK_BASE_URL"));
        assertEquals("line1\nline2", values.get("MULTILINE_NOTE"));
        assertEquals("", values.get("EMPTY_VALUE"));
    }

    /** 验证当指定 .env 文件不存在时安全返回空映射 */
    @Test
    void testMissingFileReturnsEmptyMap(@TempDir Path tempDir) {
        Map<String, String> values = DotEnvLoader.load(tempDir.resolve("non-existent.env"));
        assertTrue(values.isEmpty());
    }
}
