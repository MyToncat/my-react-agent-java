package com.example.agent.llm;

import com.example.agent.model.Message;
import com.example.agent.tool.Tool;
import java.util.Collection;
import java.util.List;

/**
 * 与具体大模型厂商解耦的对话调用抽象接口。
 * <p>同时支持同步单次返回（{@link #chat}）与流式增量回调（{@link #chatStream}）。</p>
 */
public interface LlmClient {

    /**
     * 基于当前上下文消息与可用工具定义，请求模型执行一次同步推理决策。
     *
     * @param messages       按时间顺序排列的对话历史快照
     * @param availableTools 当前可供模型选择调用的工具元数据集合
     * @return 模型返回的单步响应（思考/最终回答，以及可选的工具调用请求）
     */
    LlmResponse chat(List<Message> messages, Collection<Tool> availableTools);

    /**
     * 基于当前上下文消息与可用工具定义，以流式方式请求模型推理并实时回调增量文本。
     * <p>默认实现直接复用 {@link #chat} 并在完成后一次性回调完整文本，
     * 便于仅实现同步接口的客户端或测试桩无缝兼容流式调用。</p>
     *
     * @param messages       按时间顺序排列的对话历史快照
     * @param availableTools 当前可供模型选择调用的工具元数据集合
     * @param streamListener 流式文本增量监听器
     * @return 聚合后的完整单步响应（包含完整文本与工具调用列表）
     */
    default LlmResponse chatStream(
        List<Message> messages,
        Collection<Tool> availableTools,
        LlmStreamListener streamListener
    ) {
        LlmResponse response = chat(messages, availableTools);
        if (streamListener != null && response.thoughtOrAnswer() != null && !response.thoughtOrAnswer().isEmpty()) {
            streamListener.onContentToken(response.thoughtOrAnswer());
        }
        return response;
    }
}
