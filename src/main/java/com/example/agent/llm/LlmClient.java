package com.example.agent.llm;

import com.example.agent.model.Message;
import com.example.agent.tool.Tool;
import java.util.Collection;
import java.util.List;

/**
 * 与具体大模型厂商解耦的对话调用抽象接口。
 * <p>生产环境中可基于 JDK HttpClient + Jackson 实现 OpenAI / Gemini / Anthropic 等协议适配器。</p>
 */
public interface LlmClient {

    /**
     * 基于当前上下文消息与可用工具定义，请求模型执行一次推理决策。
     *
     * @param messages       按时间顺序排列的对话历史快照
     * @param availableTools 当前可供模型选择调用的工具元数据集合
     * @return 模型返回的单步响应（思考/最终回答，以及可选的工具调用请求）
     */
    LlmResponse chat(List<Message> messages, Collection<Tool> availableTools);
}
