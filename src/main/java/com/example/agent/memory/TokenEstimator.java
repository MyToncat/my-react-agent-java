package com.example.agent.memory;

import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import java.util.List;
import java.util.Map;

/**
 * 上下文 Token 估算器接口。
 * <p>用于在调用大模型前以低开销评估当前 {@link Message} 列表的上下文长度，
 * 作为触发历史摘要压缩（Summarization）与滑动窗口裁剪（Sliding Window）的度量基准。</p>
 * <p>默认提供无第三方依赖的中英文启发式估算器（{@link #defaultHeuristic()}）；
 * 若未来需要与特定模型（如 OpenAI tiktoken）精确对齐，可自定义实现并注入 {@link Memory}。</p>
 */
@FunctionalInterface
public interface TokenEstimator {

    /**
     * 估算单条消息在发送给大模型时占用的 Token 数（含角色与结构开销）。
     *
     * @param message 待估算的消息对象；为 {@code null} 时返回 {@code 0}
     * @return 估算的 Token 数量（非负整数）
     */
    int estimate(Message message);

    /**
     * 估算整个上下文消息列表占用的总 Token 数。
     *
     * @param messages 上下文消息列表
     * @return 总 Token 估算值（含少量会话收尾开销）
     */
    default int estimate(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int total = 3; // 每次对话请求末尾的固定格式引导开销
        for (Message message : messages) {
            total += estimate(message);
        }
        return total;
    }

    /**
     * 返回默认的轻量级启发式 Token 估算器。
     * <p>估算规则（经验保守值，宁可略高估以免触及模型硬上限）：
     * <ul>
     *   <li>每条消息固定加 {@code 4} 个结构 Token（role、分隔符等）；</li>
     *   <li>ASCII 字符（英文、数字、JSON 符号）按约 {@code 4 字符 ≈ 1 Token} 计算；</li>
     *   <li>非 ASCII 字符（中文、日韩文、Emoji 等）按约 {@code 1.5 Token / 字符} 计算；</li>
     *   <li>若包含 {@link ToolCall}，一并计入工具名与参数映射文本的长度。</li>
     * </ul>
     * </p>
     *
     * @return 默认启发式 {@link TokenEstimator} 实例
     */
    static TokenEstimator defaultHeuristic() {
        return message -> {
            if (message == null) {
                return 0;
            }
            int tokens = 4; // 单条消息结构帧开销
            tokens += estimateText(message.content());

            if (message.toolCallId() != null && !message.toolCallId().isEmpty()) {
                tokens += estimateText(message.toolCallId());
            }
            if (!message.toolCalls().isEmpty()) {
                for (ToolCall call : message.toolCalls()) {
                    tokens += 4; // tool_call 对象结构开销
                    tokens += estimateText(call.name());
                    tokens += estimateArguments(call.arguments());
                }
            }
            return tokens;
        };
    }

    /**
     * 按中英文混合经验公式估算纯文本的 Token 数量。
     *
     * @param text 待估算文本
     * @return 估算 Token 数；空文本返回 {@code 0}，非空文本至少返回 {@code 1}
     */
    static int estimateText(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int asciiCount = 0;
        int nonAsciiCount = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) <= 0x7F) {
                asciiCount++;
            } else {
                nonAsciiCount++;
            }
        }
        // ASCII 按 0.25 token/char，非 ASCII（如中文）按 1.5 token/char 保守估算
        double estimated = (asciiCount * 0.25d) + (nonAsciiCount * 1.5d);
        return Math.max(1, (int) Math.ceil(estimated));
    }

    private static int estimateArguments(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return 0;
        }
        int tokens = 2; // "{}" 开销
        for (Map.Entry<String, Object> entry : arguments.entrySet()) {
            tokens += estimateText(entry.getKey());
            tokens += estimateText(entry.getValue() == null ? "null" : String.valueOf(entry.getValue()));
            tokens += 2; // 键值分隔符与逗号开销
        }
        return tokens;
    }
}
