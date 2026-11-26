package com.example.agent.memory;

import com.example.agent.model.Message;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 基于滑动窗口的对话上下文记忆管理。
 * <p>核心约束：
 * 1. 始终保留首条 {@link Message.Role#SYSTEM} 提示词不被淘汰；
 * 2. 裁剪历史消息时，若移除了带工具调用的 ASSISTANT 消息，会连带清除紧随其后的孤立 TOOL 消息，
 *    避免破坏主流 LLM 接口要求“TOOL 必须紧跟对应 ASSISTANT toolCalls”的协议校验。</p>
 */
public class Memory {
    private final List<Message> messages = new ArrayList<>();
    private final int maxMessages;

    /**
     * 初始化记忆容器。
     *
     * @param systemPrompt 可选的系统提示词，非空时将固定置于消息队列首位
     * @param maxMessages  允许保留的最大消息条数（至少为 2，确保能容纳基础交互）
     */
    public Memory(String systemPrompt, int maxMessages) {
        if (maxMessages < 2) {
            throw new IllegalArgumentException("maxMessages must be at least 2");
        }
        this.maxMessages = maxMessages;
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            this.messages.add(Message.system(systemPrompt));
        }
    }

    /**
     * 追加一条新消息，并在超出窗口上限时触发安全裁剪。
     */
    public void add(Message message) {
        messages.add(message);
        trimIfNeeded();
    }

    /**
     * 返回当前上下文消息的只读快照，防止外部直接修改内部队列。
     */
    public List<Message> snapshot() {
        return Collections.unmodifiableList(new ArrayList<>(messages));
    }

    /**
     * 按滑动窗口上限淘汰最旧的对话消息，并确保不破坏 SYSTEM 提示词与 ASSISTANT-TOOL 配对完整性。
     */
    private void trimIfNeeded() {
        while (messages.size() > maxMessages && messages.size() > 1) {
            // 若第 0 条是 SYSTEM 消息，则从下标 1 开始淘汰最旧的对话记录
            int removeIndex = (messages.get(0).role() == Message.Role.SYSTEM) ? 1 : 0;
            if (removeIndex >= messages.size()) {
                break;
            }
            messages.remove(removeIndex);

            // 清理因上一条 ASSISTANT 消息被淘汰而变成“无主”的 TOOL 观察消息
            while (removeIndex < messages.size() && messages.get(removeIndex).role() == Message.Role.TOOL) {
                messages.remove(removeIndex);
            }
        }
    }
}
