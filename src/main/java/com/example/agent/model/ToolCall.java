package com.example.agent.model;

import java.util.Map;

/**
 * 表示大模型在推理步骤中发起的单次工具调用请求。
 *
 * @param id        工具调用唯一标识，用于与后续 {@link Message.Role#TOOL} 观察结果一一对应
 * @param name      目标工具名称，需与注册表中的工具名一致
 * @param arguments 传递给工具的结构化入参（构造时做不可变防御拷贝）
 */
public record ToolCall(
    String id,
    String name,
    Map<String, Object> arguments
) {
    public ToolCall {
        // 防御性拷贝，避免外部修改入参 Map 破坏执行轨迹的一致性
        arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
    }
}
