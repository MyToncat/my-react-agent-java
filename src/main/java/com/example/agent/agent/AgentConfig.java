package com.example.agent.agent;

/**
 * ReActAgent 的运行护栏与基础提示词配置。
 *
 * @param maxSteps          单次任务允许的最大推理-行动循环步数，防止死循环与成本失控
 * @param maxMemoryMessages 滑动窗口记忆保留的最大消息条数
 * @param systemPrompt      系统提示词，用于约束 Agent 推理风格与输出规范
 */
public record AgentConfig(
    int maxSteps,
    int maxMemoryMessages,
    String systemPrompt
) {
    public AgentConfig {
        if (maxSteps < 1) {
            throw new IllegalArgumentException("maxSteps must be >= 1");
        }
        if (maxMemoryMessages < 2) {
            throw new IllegalArgumentException("maxMemoryMessages must be >= 2");
        }
    }

    /**
     * 提供开箱即用的默认安全配置。
     */
    public static AgentConfig defaults() {
        return new AgentConfig(
            10,
            40,
            "You are a helpful ReAct agent. Think step by step, call tools when needed, and give a concise final answer."
        );
    }
}
