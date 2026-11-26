package com.example.agent.llm;

import com.example.agent.log.AgentLogger;
import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.Tool;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * 基于 JDK {@link HttpClient} 与 Jackson 实现的 OpenAI Chat Completions 兼容客户端。
 * <p>同时支持同步 JSON 返回与 SSE（{@code text/event-stream}）流式输出：
 * <ul>
 *   <li>同步模式（{@link #chat}）：发送 {@code stream=false}，解析完整响应；</li>
 *   <li>流式模式（{@link #chatStream}）：发送 {@code stream=true}，逐行读取 SSE 分片并实时触发
 *       {@link LlmStreamListener}，同时在内部聚合增量 {@code tool_calls} 与最终文本；</li>
 *   <li>网络日志：格式化记录完整的原生 HTTP 请求（URL、请求头、原始请求 JSON 体）与原生 HTTP 响应
 *       （状态码、响应头、原始响应体/SSE 数据流），并对 Authorization 头严格脱敏。</li>
 * </ul>
 * </p>
 */
public class OpenAiCompatibleLlmClient implements LlmClient {
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {};

    private final LlmConfig config;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ObjectWriter prettyWriter;
    private final AgentLogger logger;

    /** 构建默认客户端（使用默认 {@link HttpClient} 与 {@link ObjectMapper}，不输出文件日志）。 */
    public OpenAiCompatibleLlmClient(LlmConfig config) {
        this(config, AgentLogger.noop());
    }

    /** 构建带日志记录器的客户端，连接超时沿用 {@link LlmConfig#timeout()}。 */
    public OpenAiCompatibleLlmClient(LlmConfig config, AgentLogger logger) {
        this(
            config,
            HttpClient.newBuilder()
                .connectTimeout(config.timeout())
                .build(),
            new ObjectMapper(),
            logger
        );
    }

    /** 允许注入自定义 {@link HttpClient} 与 {@link ObjectMapper}（适用于单元测试或连接池复用）。 */
    public OpenAiCompatibleLlmClient(LlmConfig config, HttpClient httpClient, ObjectMapper objectMapper) {
        this(config, httpClient, objectMapper, AgentLogger.noop());
    }

    /** 全参数构造方法，支持注入 HTTP 客户端、JSON 映射器与原生网络日志记录器。 */
    public OpenAiCompatibleLlmClient(
        LlmConfig config,
        HttpClient httpClient,
        ObjectMapper objectMapper,
        AgentLogger logger
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.prettyWriter = createPrettyWriter(this.objectMapper);
        this.logger = logger == null ? AgentLogger.noop() : logger;
    }

    /**
     * 执行同步 Chat Completions 请求，记录完整原生 HTTP 请求/响应日志并解析最终结果。
     */
    @Override
    public LlmResponse chat(List<Message> messages, Collection<Tool> availableTools) {
        String endpoint = config.chatCompletionsEndpoint();
        String requestJson = buildRequestBody(messages, availableTools, false);
        HttpRequest request = buildHttpRequest(endpoint, requestJson, false);
        logRawRequest(request, requestJson);

        long startNanos = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            // 恢复当前线程中断状态，避免吞掉上层取消信号
            Thread.currentThread().interrupt();
            logger.error("LLM_ERROR", formatNetworkError(endpoint, 0L, "Request interrupted"));
            throw new LlmException("LLM request interrupted", e);
        } catch (IOException e) {
            long elapsedMs = elapsedMs(startNanos);
            logger.error("LLM_ERROR", formatNetworkError(endpoint, elapsedMs, e.getMessage()));
            throw new LlmException("Failed to call LLM endpoint: " + e.getMessage(), e);
        }

        long elapsedMs = elapsedMs(startNanos);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            logger.error(
                "LLM_ERROR",
                formatHttpError(endpoint, response.statusCode(), elapsedMs, response.headers(), response.body())
            );
            throw new LlmException(
                "LLM API returned HTTP " + response.statusCode() + ": " + response.body(),
                response.statusCode(),
                response.body()
            );
        }

        logRawResponse(response.statusCode(), elapsedMs, response.headers(), response.body(), true);
        ParsedResult parsed = parseFullJsonResponse(response.body());
        return parsed.toLlmResponse();
    }

    /**
     * 执行流式 Chat Completions 请求，实时回调增量内容并在流结束后落盘完整原生 SSE/JSON 响应日志。
     */
    @Override
    public LlmResponse chatStream(
        List<Message> messages,
        Collection<Tool> availableTools,
        LlmStreamListener streamListener
    ) {
        // 若配置显式关闭了流式开关，直接回退到同步调用并回调完整结果
        if (!config.stream()) {
            return LlmClient.super.chatStream(messages, availableTools, streamListener);
        }

        LlmStreamListener listener = streamListener == null ? LlmStreamListener.noop() : streamListener;
        String endpoint = config.chatCompletionsEndpoint();
        String requestJson = buildRequestBody(messages, availableTools, true);
        HttpRequest request = buildHttpRequest(endpoint, requestJson, true);
        logRawRequest(request, requestJson);

        long startNanos = System.nanoTime();
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            // 恢复当前线程中断状态
            Thread.currentThread().interrupt();
            logger.error("LLM_ERROR", formatNetworkError(endpoint, 0L, "Stream request interrupted"));
            throw new LlmException("LLM stream request interrupted", e);
        } catch (IOException e) {
            long elapsedMs = elapsedMs(startNanos);
            logger.error("LLM_ERROR", formatNetworkError(endpoint, elapsedMs, e.getMessage()));
            throw new LlmException("Failed to call LLM stream endpoint: " + e.getMessage(), e);
        }

        try (InputStream bodyStream = response.body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String errorBody = readAll(reader);
                long elapsedMs = elapsedMs(startNanos);
                logger.error(
                    "LLM_ERROR",
                    formatHttpError(endpoint, response.statusCode(), elapsedMs, response.headers(), errorBody)
                );
                throw new LlmException(
                    "LLM API returned HTTP " + response.statusCode() + ": " + errorBody,
                    response.statusCode(),
                    errorBody
                );
            }

            String contentType = response.headers().firstValue("Content-Type").orElse("");
            StreamOutcome outcome = readStreamOrFallbackJson(reader, contentType, listener);
            long elapsedMs = elapsedMs(startNanos);
            logRawResponse(response.statusCode(), elapsedMs, response.headers(), outcome.rawBody(), outcome.isJsonBody());
            return outcome.parsed().toLlmResponse();
        } catch (IOException e) {
            long elapsedMs = elapsedMs(startNanos);
            logger.error("LLM_ERROR", formatNetworkError(endpoint, elapsedMs, "Stream read error: " + e.getMessage()));
            throw new LlmException("Failed while reading LLM stream: " + e.getMessage(), e);
        }
    }

    /**
     * 组装带鉴权头、UTF-8 请求体与 Accept 协商头的 POST 请求对象。
     */
    private HttpRequest buildHttpRequest(String endpoint, String requestJson, boolean stream) {
        return HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(config.timeout())
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Accept", stream ? "text/event-stream" : "application/json")
            .header("Authorization", "Bearer " + config.apiKey())
            .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
            .build();
    }

    /**
     * 按标准 SSE 协议逐行读取并聚合增量，同时保留原生响应体；若网关忽略 stream=true 并直接返回 JSON，也能兼容解析。
     */
    private StreamOutcome readStreamOrFallbackJson(
        BufferedReader reader,
        String contentType,
        LlmStreamListener listener
    ) throws IOException {
        boolean isExplicitJson = contentType.contains("application/json") && !contentType.contains("event-stream");
        if (isExplicitJson) {
            String rawJson = readAll(reader);
            ParsedResult full = parseFullJsonResponse(rawJson);
            emitNonStreamTokens(full, listener);
            return new StreamOutcome(full, rawJson, true);
        }

        StringBuilder reasoningBuf = new StringBuilder();
        StringBuilder contentBuf = new StringBuilder();
        Map<Integer, PartialToolCall> partialToolCalls = new TreeMap<>();
        StringBuilder nonSseFallback = new StringBuilder();
        StringBuilder rawSseBody = new StringBuilder();

        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                rawSseBody.append(line).append('\n');
            }
            if (trimmed.isEmpty() || trimmed.startsWith(":")) {
                continue;
            }
            // 若首行即为 '{'，说明上游未返回 SSE 而是普通 JSON，收集完整内容后兜底解析
            if (!trimmed.startsWith("data:")) {
                if (trimmed.startsWith("{") || nonSseFallback.length() > 0) {
                    nonSseFallback.append(line);
                }
                continue;
            }

            String data = trimmed.substring("data:".length()).trim();
            if ("[DONE]".equals(data)) {
                break;
            }
            if (data.isEmpty()) {
                continue;
            }

            JsonNode chunk = objectMapper.readTree(data);
            JsonNode choices = chunk.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                continue;
            }
            JsonNode delta = choices.get(0).path("delta");
            if (delta.isMissingNode() || delta.isNull()) {
                continue;
            }

            // 1. 提取思考增量（例如 DeepSeek reasoning_content）
            String reasoningDelta = textOrNull(delta.get("reasoning_content"));
            if (reasoningDelta != null && !reasoningDelta.isEmpty()) {
                reasoningBuf.append(reasoningDelta);
                listener.onReasoningToken(reasoningDelta);
            }

            // 2. 提取正文增量
            String contentDelta = textOrNull(delta.get("content"));
            if (contentDelta != null && !contentDelta.isEmpty()) {
                contentBuf.append(contentDelta);
                listener.onContentToken(contentDelta);
            }

            // 3. 按 index 聚合流式分片到达的 tool_calls 参数片段
            JsonNode toolCallsDelta = delta.get("tool_calls");
            if (toolCallsDelta != null && toolCallsDelta.isArray()) {
                for (JsonNode item : toolCallsDelta) {
                    int index = item.path("index").asInt(0);
                    PartialToolCall acc = partialToolCalls.computeIfAbsent(index, k -> new PartialToolCall());
                    String id = textOrNull(item.get("id"));
                    if (id != null && !id.isEmpty()) {
                        acc.id = id;
                    }
                    JsonNode fnNode = item.path("function");
                    String name = textOrNull(fnNode.get("name"));
                    if (name != null && !name.isEmpty()) {
                        acc.name = name;
                    }
                    String argsChunk = textOrNull(fnNode.get("arguments"));
                    if (argsChunk != null) {
                        acc.arguments.append(argsChunk);
                    }
                }
            }
        }

        if (nonSseFallback.length() > 0 && contentBuf.isEmpty() && reasoningBuf.isEmpty() && partialToolCalls.isEmpty()) {
            String rawFallback = nonSseFallback.toString();
            ParsedResult fallback = parseFullJsonResponse(rawFallback);
            emitNonStreamTokens(fallback, listener);
            return new StreamOutcome(fallback, rawFallback, true);
        }

        List<ToolCall> completedCalls = new ArrayList<>(partialToolCalls.size());
        for (PartialToolCall acc : partialToolCalls.values()) {
            completedCalls.add(new ToolCall(acc.id, acc.name, parseArguments(acc.arguments.toString())));
        }
        return new StreamOutcome(
            new ParsedResult(reasoningBuf.toString(), contentBuf.toString(), completedCalls),
            rawSseBody.toString(),
            false
        );
    }

    /**
     * 当响应为非 SSE 的完整 JSON 时，一次性补充回调思考与正文监听器。
     */
    private static void emitNonStreamTokens(ParsedResult parsed, LlmStreamListener listener) {
        if (!parsed.reasoning().isEmpty()) {
            listener.onReasoningToken(parsed.reasoning());
        }
        if (!parsed.content().isEmpty()) {
            listener.onContentToken(parsed.content());
        }
    }

    /**
     * 将内部消息列表与工具定义序列化为 OpenAI / DeepSeek 兼容的请求 JSON。
     */
    String buildRequestBody(List<Message> messages, Collection<Tool> availableTools, boolean stream) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", config.model());
        root.put("temperature", config.temperature());
        root.put("stream", stream);

        ArrayNode messagesArray = root.putArray("messages");
        for (Message msg : messages) {
            messagesArray.add(serializeMessage(msg));
        }

        // 仅在存在可用工具时附加 tools 字段，避免部分网关对空数组做严格校验
        if (availableTools != null && !availableTools.isEmpty()) {
            ArrayNode toolsArray = root.putArray("tools");
            for (Tool tool : availableTools) {
                toolsArray.add(serializeTool(tool));
            }
            root.put("tool_choice", "auto");
        }

        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new LlmException("Failed to serialize LLM request payload", e);
        }
    }

    /**
     * 兼容保留无 stream 参数的重载方法供内部与单测调用。
     */
    String buildRequestBody(List<Message> messages, Collection<Tool> availableTools) {
        return buildRequestBody(messages, availableTools, false);
    }

    /**
     * 将内部消息模型转换为 OpenAI Chat Completions 协议消息对象（ASSISTANT 工具调用与 TOOL 观察结果遵循严格字段约定）。
     */
    private ObjectNode serializeMessage(Message msg) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("role", toApiRole(msg.role()));

        switch (msg.role()) {
            case SYSTEM, USER -> node.put("content", msg.content() == null ? "" : msg.content());
            case ASSISTANT -> {
                if (msg.content() != null) {
                    node.put("content", msg.content());
                } else {
                    // 部分 OpenAI 兼容网关要求纯工具调用轮次显式保留 "content": null
                    node.putNull("content");
                }
                if (!msg.toolCalls().isEmpty()) {
                    ArrayNode toolCallsArray = node.putArray("tool_calls");
                    for (ToolCall call : msg.toolCalls()) {
                        ObjectNode callNode = toolCallsArray.addObject();
                        callNode.put("id", call.id());
                        callNode.put("type", "function");
                        ObjectNode fnNode = callNode.putObject("function");
                        fnNode.put("name", call.name());
                        fnNode.put("arguments", serializeArguments(call.arguments()));
                    }
                }
            }
            case TOOL -> {
                node.put("tool_call_id", msg.toolCallId());
                node.put("content", msg.content() == null ? "" : msg.content());
            }
        }
        return node;
    }

    /**
     * 将工具元数据及其 JSON Schema 序列化为 OpenAI {@code function} 工具定义。
     */
    private ObjectNode serializeTool(Tool tool) {
        ObjectNode wrapper = objectMapper.createObjectNode();
        wrapper.put("type", "function");
        ObjectNode fn = wrapper.putObject("function");
        fn.put("name", tool.name());
        fn.put("description", tool.description());
        fn.set("parameters", objectMapper.valueToTree(tool.parametersSchema()));
        return wrapper;
    }

    /**
     * 将工具调用参数 Map 序列化为协议要求的 JSON 字符串格式。
     */
    private String serializeArguments(Map<String, Object> arguments) {
        try {
            return objectMapper.writeValueAsString(arguments == null ? Map.of() : arguments);
        } catch (JsonProcessingException e) {
            throw new LlmException("Failed to serialize tool call arguments", e);
        }
    }

    /**
     * 解析同步 Chat Completions JSON 响应（包内保留 {@link #parseResponse(String)} 便于直接测试）。
     */
    LlmResponse parseResponse(String responseBody) {
        return parseFullJsonResponse(responseBody).toLlmResponse();
    }

    /**
     * 解析非流式 Chat Completions 完整 JSON 响应，提取思考文本、正文内容与工具调用列表。
     */
    private ParsedResult parseFullJsonResponse(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new LlmException("LLM response contains no choices: " + responseBody);
            }

            JsonNode messageNode = choices.get(0).path("message");
            String content = textOrNull(messageNode.get("content"));
            String reasoning = textOrNull(messageNode.get("reasoning_content"));
            List<ToolCall> toolCalls = parseToolCalls(messageNode.get("tool_calls"));

            return new ParsedResult(
                reasoning == null ? "" : reasoning,
                content == null ? "" : content,
                toolCalls
            );
        } catch (JsonProcessingException e) {
            throw new LlmException("Failed to parse LLM JSON response: " + e.getMessage(), e);
        }
    }

    /**
     * 解析响应体中的 {@code tool_calls} 数组为内部 {@link ToolCall} 列表。
     */
    private List<ToolCall> parseToolCalls(JsonNode toolCallsNode) {
        if (toolCallsNode == null || !toolCallsNode.isArray() || toolCallsNode.isEmpty()) {
            return List.of();
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode item : toolCallsNode) {
            String id = textOrNull(item.get("id"));
            JsonNode fnNode = item.path("function");
            String name = textOrNull(fnNode.get("name"));
            String rawArgs = textOrNull(fnNode.get("arguments"));
            Map<String, Object> arguments = parseArguments(rawArgs);
            calls.add(new ToolCall(id, name, arguments));
        }
        return calls;
    }

    /**
     * 将模型返回的 JSON 字符串参数反序列化为键值对 Map，空字符串视作无参数。
     */
    private Map<String, Object> parseArguments(String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(rawArgs, MAP_TYPE_REF);
            return parsed == null ? Map.of() : parsed;
        } catch (JsonProcessingException e) {
            throw new LlmException("Invalid JSON in tool call arguments: " + rawArgs, e);
        }
    }

    /**
     * 格式化输出原生 HTTP 请求（方法、URL、真实请求头[Authorization 脱敏]、原始请求 JSON 体）。
     */
    private void logRawRequest(HttpRequest request, String requestJson) {
        StringBuilder sb = new StringBuilder();
        sb.append("URL    : ").append(request.method()).append(' ').append(request.uri());
        String headersBlock = formatHeaders(request.headers(), true);
        if (!headersBlock.isEmpty()) {
            sb.append("\nHeaders:\n").append(headersBlock);
        }
        sb.append("\nBody   :\n").append(indentLines(tryPrettyJson(requestJson), "  "));
        logger.info("LLM_REQUEST", sb.toString());
    }

    /**
     * 格式化输出原生 HTTP 响应（状态码、耗时、真实响应头、原始响应体或原生 SSE 数据流）。
     */
    private void logRawResponse(
        int statusCode,
        long elapsedMs,
        HttpHeaders headers,
        String rawBody,
        boolean prettyJsonBody
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Status : HTTP ").append(statusCode).append(" (").append(elapsedMs).append(" ms)");
        String headersBlock = formatHeaders(headers, false);
        if (!headersBlock.isEmpty()) {
            sb.append("\nHeaders:\n").append(headersBlock);
        }
        String bodyText = (rawBody == null || rawBody.isBlank())
            ? "<empty>"
            : (prettyJsonBody ? tryPrettyJson(rawBody) : rawBody.stripTrailing());
        sb.append("\nBody   :\n").append(indentLines(bodyText, "  "));
        logger.info("LLM_RESPONSE", sb.toString());
    }

    /**
     * 格式化非 2xx HTTP 错误响应日志（包含端点、状态码、耗时、响应头与原始响应体）。
     */
    private String formatHttpError(
        String endpoint,
        int statusCode,
        long elapsedMs,
        HttpHeaders headers,
        String body
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("URL    : POST ").append(endpoint)
            .append("\nStatus : HTTP ").append(statusCode).append(" (").append(elapsedMs).append(" ms)");
        String headersBlock = formatHeaders(headers, false);
        if (!headersBlock.isEmpty()) {
            sb.append("\nHeaders:\n").append(headersBlock);
        }
        if (body != null && !body.isBlank()) {
            sb.append("\nBody   :\n").append(indentLines(tryPrettyJson(body), "  "));
        }
        return sb.toString();
    }

    /**
     * 格式化网络传输、超时或线程中断阶段的异常日志。
     */
    private static String formatNetworkError(String endpoint, long elapsedMs, String error) {
        return "URL     : POST " + endpoint
            + "\nElapsed : " + elapsedMs + " ms"
            + "\nError   : " + error;
    }

    /**
     * 将 HTTP 请求头或响应头按名称大小写不敏感排序并缩进格式化。
     * <p>自动忽略 HTTP/2 伪头（以 {@code :} 开头），并在 {@code maskAuth=true} 时对 Authorization 头脱敏。</p>
     */
    private static String formatHeaders(HttpHeaders headers, boolean maskAuth) {
        if (headers == null || headers.map().isEmpty()) {
            return "";
        }
        Map<String, List<String>> sorted = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, List<String>> entry : headers.map().entrySet()) {
            String key = entry.getKey();
            if (key != null && !key.startsWith(":")) {
                sorted.put(key, entry.getValue());
            }
        }
        if (sorted.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> entry : sorted.entrySet()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            String key = entry.getKey();
            String value = String.join(", ", entry.getValue());
            if (maskAuth && "Authorization".equalsIgnoreCase(key)) {
                value = maskAuthorizationHeader(value);
            }
            sb.append("  ").append(key).append(": ").append(value);
        }
        return sb.toString();
    }

    /**
     * 尝试将原始字符串美化为多行缩进 JSON；若非合法 JSON 则原样去除尾随空白返回。
     */
    private String tryPrettyJson(String raw) {
        try {
            JsonNode node = objectMapper.readTree(raw);
            return prettyWriter.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return raw.stripTrailing();
        }
    }

    /**
     * 为多行文本的每一非空行统一添加前缀缩进（规范化 CRLF 为 LF）。
     */
    private static String indentLines(String text, String indent) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String normalized = text.replace("\r\n", "\n");
        String[] lines = normalized.split("\n", -1);
        StringBuilder sb = new StringBuilder(normalized.length() + lines.length * indent.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            if (!lines[i].isEmpty()) {
                sb.append(indent).append(lines[i]);
            }
        }
        return sb.toString();
    }

    /**
     * 对 {@code Authorization} 请求头（如 {@code Bearer sk-xxxx}）中的密钥部分做脱敏掩码处理。
     */
    private static String maskAuthorizationHeader(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return "<empty>";
        }
        String trimmed = headerValue.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, "Bearer ".length())) {
            String token = trimmed.substring("Bearer ".length()).trim();
            return "Bearer " + maskApiKey(token);
        }
        return maskApiKey(trimmed);
    }

    /**
     * 对明文 API Key 进行脱敏：长度大于 8 时仅保留前 3 位与后 4 位，其余统一替换为 {@code ****}。
     */
    static String maskApiKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return "<empty>";
        }
        String trimmed = apiKey.trim();
        if (trimmed.length() <= 8) {
            return "****";
        }
        return trimmed.substring(0, 3) + "****" + trimmed.substring(trimmed.length() - 4);
    }

    /**
     * 构造日志专用的紧凑美观 JSON 输出器（2 空格缩进、LF 换行、冒号仅右侧留空）。
     */
    private static ObjectWriter createPrettyWriter(ObjectMapper mapper) {
        Separators separators = Separators.createDefaultInstance()
            .withObjectFieldValueSpacing(Separators.Spacing.AFTER);
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter().withSeparators(separators);
        DefaultPrettyPrinter.Indenter indenter = new DefaultIndenter("  ", "\n");
        printer.indentArraysWith(indenter);
        printer.indentObjectsWith(indenter);
        return mapper.writer(printer);
    }

    /** 读取字符流全部内容并保留逐行换行结构 */
    private static String readAll(BufferedReader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    /** 计算自指定纳秒时间戳至今经过的毫秒数 */
    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /** 将内部消息角色枚举映射为 OpenAI 协议标准 role 字符串 */
    private static String toApiRole(Message.Role role) {
        return switch (role) {
            case SYSTEM -> "system";
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case TOOL -> "tool";
        };
    }

    /** 安全提取 JsonNode 文本值，缺失或显式 JSON null 时返回 {@code null} */
    private static String textOrNull(JsonNode node) {
        return (node == null || node.isNull()) ? null : node.asText();
    }

    /**
     * 暂存单个流式分片累加中的工具调用信息。
     */
    private static final class PartialToolCall {
        String id;
        String name;
        final StringBuilder arguments = new StringBuilder();
    }

    /**
     * 流式读取阶段输出封装，同时保留聚合后的解析结果与用于日志落盘的原始响应文本。
     *
     * @param parsed     聚合后的思考、正文与工具调用结果
     * @param rawBody    原生 HTTP 响应体（完整 JSON 或原始 SSE 数据流）
     * @param isJsonBody 响应体是否为完整 JSON（决定写日志时是否尝试美化缩进）
     */
    private record StreamOutcome(
        ParsedResult parsed,
        String rawBody,
        boolean isJsonBody
    ) {
    }

    /**
     * 内部聚合解析结果。
     */
    private record ParsedResult(
        String reasoning,
        String content,
        List<ToolCall> toolCalls
    ) {
        /** 优先返回正文答案；若仅有思考文本（如部分纯思考工具调用轮次）则回退使用 reasoning */
        LlmResponse toLlmResponse() {
            String thoughtOrAnswer = !content.isBlank() ? content : reasoning;
            return new LlmResponse(thoughtOrAnswer, toolCalls);
        }
    }
}
