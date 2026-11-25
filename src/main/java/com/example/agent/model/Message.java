package com.example.agent.model;

import java.util.List;

/**
 * 不可变对话消息模型，统一承载 ReAct 循环中的四类角色上下文。
 *
 * @param role       消息角色（系统指令 / 用户输入 / 模型输出 / 工具观察结果）
 * @param content    文本内容；对于 TOOL 角色，此处存放工具执行后的 Observation
 * @param toolCallId 仅 TOOL 角色使用，指向触发本次执行的 {@link ToolCall#id()}
 * @param toolCalls  仅 ASSISTANT 角色在请求调用工具时使用
 */
public record Message(
    Role role,
    String content,
    String toolCallId,
    List<ToolCall> toolCalls
) {
    /**
     * 对话消息角色枚举，对齐主流大模型 Function Calling 协议。
     */
    public enum Role {
        /** 系统提示词，定义 Agent 行为准则与角色边界 */
        SYSTEM,
        /** 用户原始问题或追加输入 */
        USER,
        /** 大模型响应，包含思考/最终答复，或待执行的工具调用列表 */
        ASSISTANT,
        /** 工具执行后返回的观察结果（Observation） */
        TOOL
    }

    public Message {
        // 保证工具调用列表非空且不可变，避免下游判空散落各处
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /** 构造系统提示词消息 */
    public static Message system(String content) {
        return new Message(Role.SYSTEM, content, null, List.of());
    }

    /** 构造用户输入消息 */
    public static Message user(String content) {
        return new Message(Role.USER, content, null, List.of());
    }

    /** 构造模型助手消息（可附带待执行的工具调用） */
    public static Message assistant(String content, List<ToolCall> toolCalls) {
        return new Message(Role.ASSISTANT, content, null, toolCalls);
    }

    /** 构造工具观察结果消息，必须绑定对应的 toolCallId */
    public static Message toolResult(String toolCallId, String observation) {
        return new Message(Role.TOOL, observation, toolCallId, List.of());
    }
}
