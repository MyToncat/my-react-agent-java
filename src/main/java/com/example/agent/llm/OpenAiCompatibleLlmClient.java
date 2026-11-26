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

    public OpenAiCompatibleLlmClient(LlmConfig config) {
        this(config, AgentLogger.noop());
    }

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

    public OpenAiCompatibleLlmClient(LlmConfig config, HttpClient httpClient, ObjectMapper objectMapper) {
        this(config, httpClient, objectMapper, AgentLogger.noop());
    }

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

    private ObjectNode serializeMessage(Message msg) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("role", toApiRole(msg.role()));

        switch (msg.role()) {
            case SYSTEM, USER -> node.put("content", msg.content() == null ? "" : msg.content());
            case ASSISTANT -> {
                if (msg.content() != null) {
                    node.put("content", msg.content());
                } else {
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

    private ObjectNode serializeTool(Tool tool) {
        ObjectNode wrapper = objectMapper.createObjectNode();
        wrapper.put("type", "function");
        ObjectNode fn = wrapper.putObject("function");
        fn.put("name", tool.name());
        fn.put("description", tool.description());
        fn.set("parameters", objectMapper.valueToTree(tool.parametersSchema()));
        return wrapper;
    }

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

    private static String formatNetworkError(String endpoint, long elapsedMs, String error) {
        return "URL     : POST " + endpoint
            + "\nElapsed : " + elapsedMs + " ms"
            + "\nError   : " + error;
    }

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

    private String tryPrettyJson(String raw) {
        try {
            JsonNode node = objectMapper.readTree(raw);
            return prettyWriter.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return raw.stripTrailing();
        }
    }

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

    private static ObjectWriter createPrettyWriter(ObjectMapper mapper) {
        Separators separators = Separators.createDefaultInstance()
            .withObjectFieldValueSpacing(Separators.Spacing.AFTER);
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter().withSeparators(separators);
        DefaultPrettyPrinter.Indenter indenter = new DefaultIndenter("  ", "\n");
        printer.indentArraysWith(indenter);
        printer.indentObjectsWith(indenter);
        return mapper.writer(printer);
    }

    private static String readAll(BufferedReader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static String toApiRole(Message.Role role) {
        return switch (role) {
            case SYSTEM -> "system";
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case TOOL -> "tool";
        };
    }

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
        LlmResponse toLlmResponse() {
            String thoughtOrAnswer = !content.isBlank() ? content : reasoning;
            return new LlmResponse(thoughtOrAnswer, toolCalls);
        }
    }
}
