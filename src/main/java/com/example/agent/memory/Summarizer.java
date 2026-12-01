package com.example.agent.memory;

import com.example.agent.model.Message;
import java.util.List;

/**
 * 历史对话摘要压缩器接口（Summarization）。
 * <p>当上下文窗口接近阈值时，{@link Memory} 会按完整对话回合切分出早期历史消息，
 * 交给本接口压缩为高密度的结构化摘要文本，并插入在系统提示词（SYSTEM）之后，
 * 从而在释放窗口空间的同时保留长期目标、约束与关键事实。</p>
 */
@FunctionalInterface
public interface Summarizer {

    /**
     * 将即将淘汰的早期对话消息与已有旧摘要合并压缩为新的结构化摘要（支持滚动增量压缩）。
     *
     * @param existingSummary 上一次压缩保留的旧摘要文本；首次压缩时为 {@code null}
     * @param evictedMessages 即将从上下文窗口中淘汰的完整对话回合消息列表（非空）
     * @return 压缩后的新摘要文本；若返回 {@code null} 或空白字符串，调用方将跳过插入摘要并退化为直接裁剪
     */
    String summarize(String existingSummary, List<Message> evictedMessages);
}
