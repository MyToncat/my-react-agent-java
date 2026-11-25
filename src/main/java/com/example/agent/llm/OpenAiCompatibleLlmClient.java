package com.example.agent.llm;

import com.example.agent.log.AgentLogger;
import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.Tool;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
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
 *   <li>关键日志：精简记录请求参数（模型、温度、消息上下文、工具名）与核心响应（思考、正文、工具调用、Token 用量），
 *       避免重复打印大段 JSON Schema 干扰阅读，并严格屏蔽 API Key。</li>
 * </ul>
 * </p>
 */
public class OpenAiCompatibleLlmClient implements LlmClient {
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {};

    private final LlmConfig config;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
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
        this.logger = logger == null ? AgentLogger.noop() : logger;
    }

    @Override
    public LlmResponse chat(List<Message> messages, Collection<Tool> availableTools) {
        String endpoint = config.chatCompletionsEndpoint();
        String requestJson = buildRequestBody(messages, availableTools, false);
        logRequestSummary(endpoint, false, messages, availableTools);

        HttpRequest request = buildHttpRequest(endpoint, requestJson);
        long startNanos = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.error("LLM_ERROR", "endpoint=" + endpoint + " | interrupted=true");
            throw new LlmException("LLM request interrupted", e);
        } catch (IOException e) {
            long elapsedMs = elapsedMs(startNanos);
            logger.error("LLM_ERROR", "endpoint=" + endpoint + " | elapsedMs=" + elapsedMs + " | error=" + e.getMessage());
            throw new LlmException("Failed to call LLM endpoint: " + e.getMessage(), e);
        }

        long elapsedMs = elapsedMs(startNanos);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            logger.error("LLM_ERROR", "status=" + response.statusCode() + " | elapsedMs=" + elapsedMs + " | body=" + response.body());
            throw new LlmException(
                "LLM API returned HTTP " + response.statusCode() + ": " + response.body(),
                response.statusCode(),
                response.body()
            );
        }

        ParsedResult parsed = parseFullJsonResponse(response.body());
        logResponseSummary(response.statusCode(), elapsedMs, parsed);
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
        logRequestSummary(endpoint, true, messages, availableTools);

        HttpRequest request = buildHttpRequest(endpoint, requestJson);
        long startNanos = System.nanoTime();
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.error("LLM_ERROR", "endpoint=" + endpoint + " | interrupted=true");
            throw new LlmException("LLM stream request interrupted", e);
        } catch (IOException e) {
            long elapsedMs = elapsedMs(startNanos);
            logger.error("LLM_ERROR", "endpoint=" + endpoint + " | elapsedMs=" + elapsedMs + " | error=" + e.getMessage());
            throw new LlmException("Failed to call LLM stream endpoint: " + e.getMessage(), e);
        }

        try (InputStream bodyStream = response.body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String errorBody = readAll(reader);
                long elapsedMs = elapsedMs(startNanos);
                logger.error("LLM_ERROR", "status=" + response.statusCode() + " | elapsedMs=" + elapsedMs + " | body=" + errorBody);
                throw new LlmException(
                    "LLM API returned HTTP " + response.statusCode() + ": " + errorBody,
                    response.statusCode(),
                    errorBody
                );
            }

            ParsedResult parsed = readStreamOrFallbackJson(reader, response, listener);
            long elapsedMs = elapsedMs(startNanos);
            logResponseSummary(response.statusCode(), elapsedMs, parsed);
            return parsed.toLlmResponse();
        } catch (IOException e) {
            long elapsedMs = elapsedMs(startNanos);
            logger.error("LLM_ERROR", "endpoint=" + endpoint + " | elapsedMs=" + elapsedMs + " | streamReadError=" + e.getMessage());
            throw new LlmException("Failed while reading LLM stream: " + e.getMessage(), e);
        }
    }

    private HttpRequest buildHttpRequest(String endpoint, String requestJson) {
        return HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(config.timeout())
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Authorization", "Bearer " + config.apiKey())
            .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
            .build();
    }

    /**
     * 按标准 SSE 协议逐行读取并聚合增量；若网关忽略 stream=true 并直接返回 JSON，也能兼容解析。
     */
    private ParsedResult readStreamOrFallbackJson(
        BufferedReader reader,
        HttpResponse<InputStream> response,
        LlmStreamListener listener
    ) throws IOException {
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        boolean isExplicitJson = contentType.contains("application/json") && !contentType.contains("event-stream");
        if (isExplicitJson) {
            ParsedResult full = parseFullJsonResponse(readAll(reader));
            emitNonStreamTokens(full, listener);
            return full;
        }

        StringBuilder reasoningBuf = new StringBuilder();
        StringBuilder contentBuf = new StringBuilder();
        Map<Integer, PartialToolCall> partialToolCalls = new TreeMap<>();
        String usageSummary = null;
        StringBuilder nonSseFallback = new StringBuilder();

        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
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
            JsonNode usageNode = chunk.get("usage");
            if (usageNode != null && !usageNode.isNull()) {
                usageSummary = usageNode.toString();
            }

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
            ParsedResult fallback = parseFullJsonResponse(nonSseFallback.toString());
            emitNonStreamTokens(fallback, listener);
            return fallback;
        }

        List<ToolCall> completedCalls = new ArrayList<>(partialToolCalls.size());
        for (PartialToolCall acc : partialToolCalls.values()) {
            completedCalls.add(new ToolCall(acc.id, acc.name, parseArguments(acc.arguments.toString())));
        }
        return new ParsedResult(reasoningBuf.toString(), contentBuf.toString(), completedCalls, usageSummary);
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

            JsonNode usageNode = root.get("usage");
            String usageSummary = (usageNode != null && !usageNode.isNull()) ? usageNode.toString() : null;

            return new ParsedResult(
                reasoning == null ? "" : reasoning,
                content == null ? "" : content,
                toolCalls,
                usageSummary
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
     * 精简记录请求参数：展示模型、温度、流式开关、消息数组及可用工具名列表，避免重复打印工具 Schema。
     */
    private void logRequestSummary(
        String endpoint,
        boolean stream,
        List<Message> messages,
        Collection<Tool> availableTools
    ) {
        List<String> toolNames = availableTools == null
            ? List.of()
            : availableTools.stream().map(Tool::name).toList();
        try {
            ArrayNode msgArray = objectMapper.createArrayNode();
            for (Message msg : messages) {
                msgArray.add(serializeMessage(msg));
            }
            logger.info(
                "LLM_REQUEST",
                "endpoint=" + endpoint
                    + " | model=" + config.model()
                    + " | temperature=" + config.temperature()
                    + " | stream=" + stream
                    + " | tools=" + toolNames
                    + "\nmessages=" + objectMapper.writeValueAsString(msgArray)
            );
        } catch (JsonProcessingException e) {
            logger.info("LLM_REQUEST", "endpoint=" + endpoint + " | model=" + config.model() + " | messagesCount=" + messages.size());
        }
    }

    /**
     * 精简记录模型核心响应字段（思考文本、正文、工具调用及 Token 用量），方便学习对比每轮决策。
     */
    private void logResponseSummary(int statusCode, long elapsedMs, ParsedResult parsed) {
        StringBuilder sb = new StringBuilder();
        sb.append("status=").append(statusCode).append(" | elapsedMs=").append(elapsedMs);
        if (!parsed.reasoning().isBlank()) {
            sb.append("\nreasoning=").append(parsed.reasoning());
        }
        if (!parsed.content().isBlank()) {
            sb.append("\ncontent=").append(parsed.content());
        }
        if (!parsed.toolCalls().isEmpty()) {
            sb.append("\ntoolCalls=").append(parsed.toolCalls());
        }
        if (parsed.usageSummary() != null) {
            sb.append("\nusage=").append(parsed.usageSummary());
        }
        logger.info("LLM_RESPONSE", sb.toString());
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

    /**
     * 内部聚合解析结果，分离 reasoning、content 与 usage，既便于构建 LlmResponse 也便于精简日志。
     */
    private record ParsedResult(
        String reasoning,
        String content,
        List<ToolCall> toolCalls,
        String usageSummary
    ) {
        LlmResponse toLlmResponse() {
            String thoughtOrAnswer = !content.isBlank() ? content : reasoning;
            return new LlmResponse(thoughtOrAnswer, toolCalls);
        }
    }
}
