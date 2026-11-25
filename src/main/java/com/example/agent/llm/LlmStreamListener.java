package com.example.agent.llm;

/**
 * 大模型流式输出回调监听器。
 * <p>用于在 SSE 流式响应过程中实时接收思考过程增量与正文回答增量，提升交互响应速度。</p>
 */
public interface LlmStreamListener {

    /**
     * 接收到模型推理思考增量文本（如 DeepSeek 模型返回的 {@code reasoning_content}）。
     *
     * @param token 本次到达的思考文本片段
     */
    default void onReasoningToken(String token) {
    }

    /**
     * 接收到模型正文回复增量文本（即标准 {@code delta.content}）。
     *
     * @param token 本次到达的正文文本片段
     */
    default void onContentToken(String token) {
    }

    /**
     * 返回空操作监听器，适用于无需实时渲染增量文本的场景。
     */
    static LlmStreamListener noop() {
        return new LlmStreamListener() {};
    }
}
