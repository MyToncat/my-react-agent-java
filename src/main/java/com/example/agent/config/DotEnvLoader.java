package com.example.agent.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 轻量级 {@code .env} 配置文件加载器（零外部依赖）。
 * <p>支持的语法特性：
 * <ul>
 *   <li>空行与 {@code #} 开头的整行注释</li>
 *   <li>可选的 {@code export } 前缀（兼容 Shell 脚本格式）</li>
 *   <li>单引号 {@code '...'} 与双引号 {@code "..."} 包裹的值（支持双引号内常见转义符）</li>
 *   <li>未加引号时的行尾 {@code  # 注释} 剥离（保留值中间的 {@code #}，如 URL 片段）</li>
 *   <li>UTF-8 BOM 头自动兼容</li>
 * </ul>
 * </p>
 */
public final class DotEnvLoader {
    /** 支持通过 JVM 参数 {@code -Dagent.env.file=...} 指定自定义配置文件路径 */
    public static final String ENV_FILE_PROPERTY = "agent.env.file";
    /** 支持通过环境变量 {@code AGENT_ENV_FILE} 指定自定义配置文件路径 */
    public static final String ENV_FILE_VAR = "AGENT_ENV_FILE";

    private DotEnvLoader() {
    }

    /**
     * 按约定优先级自动定位并加载默认 {@code .env} 文件：
     * <ol>
     *   <li>JVM 系统属性 {@code -Dagent.env.file} 或环境变量 {@code AGENT_ENV_FILE}</li>
     *   <li>当前工作目录下的 {@code .env}</li>
     *   <li>工程子目录 {@code react-agent-java/.env}（便于从上级目录启动）</li>
     * </ol>
     * 若未找到任何可读文件，则安全返回空 Map。
     */
    public static LoadResult loadDefault() {
        Optional<Path> resolved = resolveDefaultPath();
        if (resolved.isEmpty()) {
            return new LoadResult(null, Map.of());
        }
        Path path = resolved.get();
        return new LoadResult(path, load(path));
    }

    /**
     * 从指定路径解析 {@code .env} 键值对；文件不存在时返回空 Map。
     *
     * @param envFile {@code .env} 文件路径
     * @return 保持声明顺序的只读键值映射
     */
    public static Map<String, String> load(Path envFile) {
        if (envFile == null || !Files.isRegularFile(envFile)) {
            return Map.of();
        }
        try {
            List<String> lines = Files.readAllLines(envFile, StandardCharsets.UTF_8);
            return parseLines(lines);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read .env file: " + envFile.toAbsolutePath(), e);
        }
    }

    /**
     * 解析文本行列表为键值对，便于单元测试直接构造输入。
     */
    public static Map<String, String> parseLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (i == 0 && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                // 去除 Windows 编辑器可能写入的 UTF-8 BOM
                line = line.substring(1);
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("export ")) {
                trimmed = trimmed.substring("export ".length()).trim();
            }

            // 仅按第一个 '=' 切分，保证 Token 或 URL 中包含 '=' 时不被截断
            int eqIndex = trimmed.indexOf('=');
            if (eqIndex <= 0) {
                continue;
            }
            String key = trimmed.substring(0, eqIndex).trim();
            if (key.isEmpty()) {
                continue;
            }
            String rawValue = trimmed.substring(eqIndex + 1).trim();
            result.put(key, parseValue(rawValue));
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * 按约定优先级解析默认 {@code .env} 文件路径；若显式配置了路径但文件不存在则立即抛错。
     */
    private static Optional<Path> resolveDefaultPath() {
        String explicit = System.getProperty(ENV_FILE_PROPERTY);
        if (explicit == null || explicit.isBlank()) {
            explicit = System.getenv(ENV_FILE_VAR);
        }
        if (explicit != null && !explicit.isBlank()) {
            Path explicitPath = Path.of(explicit.trim());
            if (!Files.isRegularFile(explicitPath)) {
                throw new IllegalStateException("Configured .env file does not exist: " + explicitPath.toAbsolutePath());
            }
            return Optional.of(explicitPath);
        }

        List<Path> candidates = List.of(
            Path.of(".env"),
            Path.of("react-agent-java", ".env")
        );
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /**
     * 解析等号右侧配置值，区分双引号（支持转义）、单引号（字面量）与无引号（剥离行尾注释）三种形态。
     */
    private static String parseValue(String rawValue) {
        if (rawValue.isEmpty()) {
            return "";
        }
        char first = rawValue.charAt(0);
        if (first == '"' && rawValue.length() >= 2) {
            int closing = findClosingQuote(rawValue, '"');
            if (closing > 0) {
                return unescapeDoubleQuoted(rawValue.substring(1, closing));
            }
        } else if (first == '\'' && rawValue.length() >= 2) {
            int closing = rawValue.indexOf('\'', 1);
            if (closing > 0) {
                // 单引号内保持字面原值，不做转义替换
                return rawValue.substring(1, closing);
            }
        }

        // 未加引号时，仅剥离前面带空白字符的 '#' 行尾注释
        for (int i = 0; i < rawValue.length(); i++) {
            if (rawValue.charAt(i) == '#' && i > 0 && Character.isWhitespace(rawValue.charAt(i - 1))) {
                return rawValue.substring(0, i).trim();
            }
        }
        return rawValue;
    }

    /**
     * 查找与首字符配对的闭合引号位置，自动跳过反斜杠转义后的引号字符。
     */
    private static int findClosingQuote(String value, char quote) {
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                i++;
                continue;
            }
            if (c == quote) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 还原双引号字符串中常见的转义序列（{@code \n}、{@code \r}、{@code \t}、{@code \"}、{@code \\}）。
     */
    private static String unescapeDoubleQuoted(String content) {
        StringBuilder sb = new StringBuilder(content.length());
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '\\' && i + 1 < content.length()) {
                char next = content.charAt(++i);
                switch (next) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    default -> sb.append('\\').append(next);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * 封装默认加载结果，包含命中的文件路径（可为 null）与解析出的键值集合。
     */
    public record LoadResult(Path sourcePath, Map<String, String> values) {
        public LoadResult {
            values = values == null ? Map.of() : Map.copyOf(values);
        }
    }
}
