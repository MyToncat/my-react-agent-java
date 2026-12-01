package com.example.agent.memory;

/**
 * 分层上下文记忆配置：同时约束“工具观测截断”、“历史摘要压缩水位”与“滑动窗口硬上限”。
 * <p>四层协同防护机制说明：
 * <ol>
 *   <li><b>工具输出截断（{@code maxToolOutputChars}）</b>：在入队前对超长 {@code TOOL} 观察结果保留头尾并省略中间冗余，防止单次检索撑爆窗口；</li>
 *   <li><b>历史摘要压缩（{@code summarizeTriggerTokens} + {@code recentTurnsToKeep}）</b>：当上下文估算 Token 超过触发阈值时，
 *       保留最近 {@code recentTurnsToKeep} 个完整对话回合原文，将更早的完整回合交由 {@link Summarizer} 压缩为结构化摘要；</li>
 *   <li><b>滑动窗口硬兜底（{@code maxTokens} + {@code maxMessages}）</b>：若压缩后（或未配置摘要器时）仍超过 Token 或条数上限，
 *       按滑动窗口策略淘汰最老消息，并确保不破坏 {@code ASSISTANT -> TOOL} 调用链与 {@code SYSTEM} 指令。</li>
 * </ol>
 * </p>
 *
 * @param maxMessages            允许保留的最大消息条数硬上限（至少为 2）
 * @param maxTokens              允许保留的最大估算 Token 硬上限（至少为 100）
 * @param summarizeTriggerTokens 触发历史摘要压缩的 Token 水位线（需在 {@code [50, maxTokens]} 范围内）
 * @param recentTurnsToKeep      触发摘要压缩时强制原样保留在热窗口内的最近完整回合数（至少为 1）
 * @param maxToolOutputChars     单条 {@code TOOL} 观察结果允许保留的最大字符数，超出将执行头尾截断（至少为 50）
 */
public record MemoryConfig(
    int maxMessages,
    int maxTokens,
    int summarizeTriggerTokens,
    int recentTurnsToKeep,
    int maxToolOutputChars
) {
    /** 默认保留的最大消息条数 */
    public static final int DEFAULT_MAX_MESSAGES = 40;
    /** 默认上下文估算 Token 硬上限 */
    public static final int DEFAULT_MAX_TOKENS = 8000;
    /** 默认触发摘要压缩的水位线（约占 Token 上限的 75%） */
    public static final int DEFAULT_SUMMARIZE_TRIGGER_TOKENS = 6000;
    /** 默认原样保留在热窗口的最近完整对话轮次数 */
    public static final int DEFAULT_RECENT_TURNS_TO_KEEP = 2;
    /** 默认单条工具观察结果的最大字符数 */
    public static final int DEFAULT_MAX_TOOL_OUTPUT_CHARS = 2000;

    public MemoryConfig {
        if (maxMessages < 2) {
            throw new IllegalArgumentException("maxMessages must be >= 2");
        }
        if (maxTokens < 100) {
            throw new IllegalArgumentException("maxTokens must be >= 100");
        }
        if (summarizeTriggerTokens < 50 || summarizeTriggerTokens > maxTokens) {
            throw new IllegalArgumentException(
                "summarizeTriggerTokens must be between 50 and maxTokens (" + maxTokens + ")"
            );
        }
        if (recentTurnsToKeep < 1) {
            throw new IllegalArgumentException("recentTurnsToKeep must be >= 1");
        }
        if (maxToolOutputChars < 50) {
            throw new IllegalArgumentException("maxToolOutputChars must be >= 50");
        }
    }

    /**
     * 返回开箱即用的生产级分层记忆默认配置。
     */
    public static MemoryConfig defaults() {
        return new MemoryConfig(
            DEFAULT_MAX_MESSAGES,
            DEFAULT_MAX_TOKENS,
            DEFAULT_SUMMARIZE_TRIGGER_TOKENS,
            DEFAULT_RECENT_TURNS_TO_KEEP,
            DEFAULT_MAX_TOOL_OUTPUT_CHARS
        );
    }

    /**
     * 构造仅启用“Token 预算滑动窗口 + 工具输出截断”的配置（不额外触发摘要模型调用）。
     *
     * @param maxMessages        最大消息条数
     * @param maxTokens          最大估算 Token 数
     * @param maxToolOutputChars 单条工具返回最大字符数
     * @return 对应记忆配置
     */
    public static MemoryConfig slidingWindowOnly(int maxMessages, int maxTokens, int maxToolOutputChars) {
        return new MemoryConfig(maxMessages, maxTokens, maxTokens, 1, maxToolOutputChars);
    }

    /**
     * 兼容旧版仅按消息条数限制的构造方法：除 {@code maxMessages} 外其余限制设为不触发的宽松值。
     *
     * @param maxMessages 允许保留的最大消息条数
     * @return 仅按消息条数滑动裁剪的兼容配置
     */
    public static MemoryConfig withMaxMessages(int maxMessages) {
        return new MemoryConfig(
            maxMessages,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            1,
            Integer.MAX_VALUE
        );
    }
}
