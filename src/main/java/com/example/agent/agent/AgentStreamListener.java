package com.example.agent.agent;

import com.example.agent.llm.LlmStreamListener;
import com.example.agent.model.ToolCall;

/**
 * ReAct Agent 流式执行事件监听器。
 * <p>用于向控制台、Web SSE 接口或 UI 实时推送模型思考增量、正文回复增量以及工具调用进度。</p>
 */
public interface AgentStreamListener extends LlmStreamListener {

    /**
     * 当工具即将被执行时触发（可用于前端展示“正在调用工具...”状态）。
     */
    default void onToolStart(int step, ToolCall toolCall) {
    }

    /**
     * 当工具执行完毕并得到观察结果时触发。
     */
    default void onToolResult(int step, ToolCall toolCall, String observation, long elapsedMs) {
    }

    /**
     * 返回空操作监听器，适用于无需实时渲染事件的场景。
     */
    static AgentStreamListener noop() {
        return new AgentStreamListener() {};
    }
}
