package com.example.agent.agent;

import com.example.agent.memory.MemoryConfig;
import java.util.Objects;

/**
 * ReActAgent 的运行护栏、基础提示词与分层记忆配置。
 *
 * @param maxSteps          单次任务允许的最大推理-行动循环步数，防止死循环与成本失控
 * @param maxMemoryMessages 滑动窗口记忆保留的最大消息条数（与 {@code memoryConfig.maxMessages()} 保持兼容）
 * @param systemPrompt      系统提示词，用于约束 Agent 推理风格与输出规范
 * @param memoryConfig      分层上下文记忆配置（含工具截断、摘要触发水位与 Token 滑动窗口上限）
 */
public record AgentConfig(
    int maxSteps,
    int maxMemoryMessages,
    String systemPrompt,
    MemoryConfig memoryConfig
) {
    public AgentConfig {
        if (maxSteps < 1) {
            throw new IllegalArgumentException("maxSteps must be >= 1");
        }
        if (maxMemoryMessages < 2) {
            throw new IllegalArgumentException("maxMemoryMessages must be >= 2");
        }
        memoryConfig = memoryConfig == null
            ? MemoryConfig.withMaxMessages(maxMemoryMessages)
            : memoryConfig;
    }

    /**
     * 兼容旧版 3 参数构造方法：仅按消息条数限制记忆窗口。
     */
    public AgentConfig(int maxSteps, int maxMemoryMessages, String systemPrompt) {
        this(maxSteps, maxMemoryMessages, systemPrompt, MemoryConfig.withMaxMessages(maxMemoryMessages));
    }

    /**
     * 使用指定分层记忆配置构建 AgentConfig（自动对齐 {@code maxMemoryMessages}）。
     */
    public AgentConfig(int maxSteps, String systemPrompt, MemoryConfig memoryConfig) {
        this(
            maxSteps,
            Objects.requireNonNull(memoryConfig, "memoryConfig must not be null").maxMessages(),
            systemPrompt,
            memoryConfig
        );
    }

    /**
     * 提供开箱即用的默认安全配置（默认启用分层记忆：工具输出截断 + 6000 Token 摘要触发 + 8000 Token 硬上限）。
     */
    public static AgentConfig defaults() {
        MemoryConfig defaultMemory = MemoryConfig.defaults();
        return new AgentConfig(
            10,
            defaultMemory.maxMessages(),
            "You are a helpful ReAct agent. Think step by step, call tools when needed, and give a concise final answer.",
            defaultMemory
        );
    }
}
