package com.example.agent.llm;

import com.example.agent.model.ToolCall;
import java.util.List;

/**
 * 大模型单步推理响应结果。
 *
 * @param thoughtOrAnswer 模型的思考内容（当需要调工具时）或最终答复（当无需调工具时）
 * @param toolCalls       模型请求调用的工具列表；为空时表示推理结束
 */
public record LlmResponse(
    String thoughtOrAnswer,
    List<ToolCall> toolCalls
) {
    public LlmResponse {
        // 统一归一化为空列表，简化循环终止判断
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /**
     * 判断模型本轮是否请求执行工具。
     */
    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
