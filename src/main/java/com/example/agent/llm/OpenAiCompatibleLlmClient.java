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
import java.io.IOException;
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

/**
 * 基于 JDK {@link HttpClient} 与 Jackson 实现的 OpenAI Chat Completions 兼容客户端。
 * <p>可直接对接 DeepSeek（如 {@code deepseek-flash}、{@code deepseek-chat}）、OpenAI
 * 以及其他遵循 {@code /chat/completions} 与 Function Calling 协议的大模型接口。</p>
 */
public class OpenAiCompatibleLlmClient implements LlmClient {
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {};

    private final LlmConfig config;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final AgentLogger logger;

    /**
     * 使用默认 JDK HttpClient 与 ObjectMapper 构建客户端。
     */
    public OpenAiCompatibleLlmClient(LlmConfig config) {
        this(config, AgentLogger.noop());
    }

    /**
     * 使用默认 HTTP 客户端并注入文件日志记录器（自动记录请求与响应体，且严禁记录 API Key）。
     */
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

    /**
     * 允许注入自定义 HttpClient 与 ObjectMapper，便于单测替换或复用连接池。
     */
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
        String requestJson = buildRequestBody(messages, availableTools);
        // 安全规范：仅记录请求端点、模型和 JSON 负载，绝不输出 Authorization 请求头或 apiKey
        logger.info("LLM_HTTP_REQUEST", "endpoint=" + endpoint + " | payload=" + requestJson);

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(config.timeout())
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Authorization", "Bearer " + config.apiKey())
            .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
            .build();

        long startNanos = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            // 恢复线程中断状态，遵循并发编程规范
            Thread.currentThread().interrupt();
            logger.error("LLM_HTTP_ERROR", "endpoint=" + endpoint + " | interrupted=true");
            throw new LlmException("LLM request interrupted", e);
        } catch (IOException e) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            logger.error("LLM_HTTP_ERROR", "endpoint=" + endpoint + " | elapsedMs=" + elapsedMs + " | error=" + e.getMessage());
            throw new LlmException("Failed to call LLM endpoint: " + e.getMessage(), e);
        }

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            logger.error(
                "LLM_HTTP_ERROR",
                "status=" + response.statusCode() + " | elapsedMs=" + elapsedMs + " | body=" + response.body()
            );
            throw new LlmException(
                "LLM API returned HTTP " + response.statusCode() + ": " + response.body(),
                response.statusCode(),
                response.body()
            );
        }

        logger.info(
            "LLM_HTTP_RESPONSE",
            "status=" + response.statusCode() + " | elapsedMs=" + elapsedMs + " | body=" + response.body()
        );
        return parseResponse(response.body());
    }

    /**
     * 将内部消息列表与工具定义序列化为 OpenAI / DeepSeek 兼容的请求 JSON。
     */
    String buildRequestBody(List<Message> messages, Collection<Tool> availableTools) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", config.model());
        root.put("temperature", config.temperature());
        root.put("stream", false);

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

    private ObjectNode serializeMessage(Message msg) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("role", toApiRole(msg.role()));

        switch (msg.role()) {
            case SYSTEM, USER -> node.put("content", msg.content() == null ? "" : msg.content());
            case ASSISTANT -> {
                // 发起 tool_calls 时 content 允许为空或携带思考文本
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
                        // OpenAI / DeepSeek 协议要求 function.arguments 必须是 JSON 字符串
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
     * 解析标准 Chat Completions 响应，提取思考文本、最终答复及 tool_calls。
     */
    LlmResponse parseResponse(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new LlmException("LLM response contains no choices: " + responseBody);
            }

            JsonNode messageNode = choices.get(0).path("message");
            String content = textOrNull(messageNode.get("content"));
            // 兼容 DeepSeek 推理模型可能返回的 reasoning_content 字段
            String reasoningContent = textOrNull(messageNode.get("reasoning_content"));
            String thoughtOrAnswer = (content != null && !content.isBlank())
                ? content
                : (reasoningContent != null ? reasoningContent : "");

            List<ToolCall> toolCalls = parseToolCalls(messageNode.get("tool_calls"));
            return new LlmResponse(thoughtOrAnswer, toolCalls);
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
}
