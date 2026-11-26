package com.example.agent.llm;

import com.example.agent.config.DotEnvLoader;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 大模型 HTTP 客户端配置项（兼容 DeepSeek、OpenAI 及各类 OpenAI 兼容网关）。
 * <p>支持从系统环境变量以及 {@code .env} 配置文件自动加载配置，优先级为：
 * <strong>系统环境变量 &gt; {@code .env} 配置文件 &gt; 默认值</strong>。</p>
 *
 * @param baseUrl     API 基础地址（例如 {@code https://api.deepseek.com} 或 {@code https://api.openai.com/v1}）
 * @param apiKey      鉴权密钥（Bearer Token）
 * @param model       目标模型标识（例如 {@code deepseek-flash}、{@code deepseek-chat}）
 * @param temperature 采样温度，ReAct 工具调用场景建议使用较低温度（如 0.2）以提升参数稳定性
 * @param timeout     单次 HTTP 请求超时时长
 * @param stream      是否默认启用 SSE 流式输出
 */
public record LlmConfig(
    String baseUrl,
    String apiKey,
    String model,
    double temperature,
    Duration timeout,
    boolean stream
) {
    /** DeepSeek 官方默认 API 基础地址 */
    public static final String DEFAULT_DEEPSEEK_BASE_URL = "https://api.deepseek.com";
    /** 默认温度：兼顾推理与结构化函数调用的稳定性 */
    public static final double DEFAULT_TEMPERATURE = 0.2;
    /** 默认请求超时时间 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    /** 默认开启流式输出 */
    public static final boolean DEFAULT_STREAM = true;

    public LlmConfig {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must not be blank");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("apiKey must not be blank");
        }
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("model must not be blank");
        }
        if (temperature < 0.0 || temperature > 2.0) {
            throw new IllegalArgumentException("temperature must be between 0.0 and 2.0");
        }
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        // 统一去掉末尾多余斜杠，便于后续拼接端点路径
        baseUrl = stripTrailingSlashes(baseUrl.trim());
    }

    /**
     * 兼容 5 参数构造重载（默认开启流式输出）。
     */
    public LlmConfig(String baseUrl, String apiKey, String model, double temperature, Duration timeout) {
        this(baseUrl, apiKey, model, temperature, timeout, DEFAULT_STREAM);
    }

    /**
     * 使用 DeepSeek 默认地址和推荐参数快速构建配置。
     */
    public static LlmConfig deepSeek(String apiKey, String model) {
        return new LlmConfig(
            DEFAULT_DEEPSEEK_BASE_URL,
            apiKey,
            model,
            DEFAULT_TEMPERATURE,
            DEFAULT_TIMEOUT,
            DEFAULT_STREAM
        );
    }

    /**
     * 尝试加载配置（同时读取系统环境变量与默认 {@code .env} 文件）。
     * <p>当未检测到有效 API Key 时返回 {@link Optional#empty()}，方便调用方决定是否降级为离线模式。</p>
     *
     * @param defaultModel 未显式指定模型时使用的默认模型名
     * @return 配置完整时返回 {@link LlmConfig}，否则返回空
     */
    public static Optional<LlmConfig> tryLoad(String defaultModel) {
        DotEnvLoader.LoadResult dotEnv = DotEnvLoader.loadDefault();
        return fromSources(System.getenv(), dotEnv.values(), defaultModel);
    }

    /**
     * 加载配置（系统环境变量优先，其次读取默认 {@code .env} 文件）；缺失 API Key 时抛出异常。
     */
    public static LlmConfig load(String defaultModel) {
        return tryLoad(defaultModel).orElseThrow(() -> new IllegalStateException(
            "Missing API key: please configure DEEPSEEK_API_KEY / LLM_API_KEY in .env or environment variables"
        ));
    }

    /**
     * 从指定的 {@code .env} 文件与当前系统环境变量加载配置。
     */
    public static LlmConfig load(Path envFile, String defaultModel) {
        Map<String, String> dotEnvValues = DotEnvLoader.load(envFile);
        return fromSources(System.getenv(), dotEnvValues, defaultModel).orElseThrow(() ->
            new IllegalStateException("Missing API key in " + envFile + " or environment variables")
        );
    }

    /**
     * 兼容旧方法名，等价于 {@link #load(String)}（支持系统环境变量与 {@code .env} 文件）。
     */
    public static LlmConfig fromEnv(String defaultModel) {
        return load(defaultModel);
    }

    /**
     * 从主配置源（如系统环境变量）与次配置源（如 {@code .env} 文件）合并构建 {@link LlmConfig}。
     */
    static Optional<LlmConfig> fromSources(
        Map<String, String> primaryEnv,
        Map<String, String> dotEnv,
        String defaultModel
    ) {
        String apiKey = resolveKey(primaryEnv, dotEnv, "DEEPSEEK_API_KEY", "LLM_API_KEY");
        if (apiKey == null) {
            return Optional.empty();
        }
        String baseUrl = resolveKey(primaryEnv, dotEnv, "DEEPSEEK_BASE_URL", "LLM_BASE_URL");
        if (baseUrl == null) {
            baseUrl = DEFAULT_DEEPSEEK_BASE_URL;
        }
        String model = resolveKey(primaryEnv, dotEnv, "DEEPSEEK_MODEL", "LLM_MODEL");
        if (model == null) {
            model = defaultModel;
        }
        double temperature = parseDoubleOrDefault(
            resolveKey(primaryEnv, dotEnv, "LLM_TEMPERATURE"),
            DEFAULT_TEMPERATURE,
            "LLM_TEMPERATURE"
        );
        long timeoutSeconds = parseLongOrDefault(
            resolveKey(primaryEnv, dotEnv, "LLM_TIMEOUT_SECONDS"),
            DEFAULT_TIMEOUT.toSeconds(),
            "LLM_TIMEOUT_SECONDS"
        );
        boolean stream = parseBooleanOrDefault(
            resolveKey(primaryEnv, dotEnv, "LLM_STREAM"),
            DEFAULT_STREAM
        );
        return Optional.of(new LlmConfig(
            baseUrl,
            apiKey,
            model,
            temperature,
            Duration.ofSeconds(timeoutSeconds),
            stream
        ));
    }

    /**
     * 解析最终的 Chat Completions 请求地址。
     * <p>兼容完整端点（已含 {@code /chat/completions}）、带 {@code /v1} 前缀的网关地址、
     * 以及类似 {@code https://api.deepseek.com} 的根地址。</p>
     */
    public String chatCompletionsEndpoint() {
        if (baseUrl.endsWith("/chat/completions")) {
            return baseUrl;
        }
        return baseUrl + "/chat/completions";
    }

    /**
     * 按键名优先级从主配置源（系统环境变量）与次配置源（.env 文件）中读取首个非空配置项。
     */
    private static String resolveKey(
        Map<String, String> primaryEnv,
        Map<String, String> dotEnv,
        String... keys
    ) {
        for (String key : keys) {
            String value = primaryEnv == null ? null : primaryEnv.get(key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        for (String key : keys) {
            String value = dotEnv == null ? null : dotEnv.get(key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    /** 解析浮点型配置项，未配置时返回默认值，格式非法时抛出包含键名的明确异常 */
    private static double parseDoubleOrDefault(String raw, double defaultValue, String keyName) {
        if (raw == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid numeric value for " + keyName + ": " + raw, e);
        }
    }

    /** 解析长整型配置项，未配置时返回默认值，格式非法时抛出包含键名的明确异常 */
    private static long parseLongOrDefault(String raw, long defaultValue, String keyName) {
        if (raw == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer value for " + keyName + ": " + raw, e);
        }
    }

    /** 解析布尔型配置项，未配置时返回默认值 */
    private static boolean parseBooleanOrDefault(String raw, boolean defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        return Boolean.parseBoolean(raw);
    }

    /** 剥离基础 URL 末尾多余的反斜杠/正斜杠，避免端点拼接出现双斜杠 */
    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}
