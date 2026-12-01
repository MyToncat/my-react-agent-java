package com.example.agent.memory;

import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmResponse;
import com.example.agent.log.AgentLogger;
import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 基于 {@link LlmClient} 实现的滚动历史摘要压缩器。
 * <p>核心工程设计：
 * <ul>
 *   <li><b>滚动增量压缩（Rolling Summary）</b>：将上一次的 {@code existingSummary} 与本次待淘汰的
 *       {@code evictedMessages} 一起交给大模型合并提炼，避免重复重算更早的原始消息；</li>
 *   <li><b>有目标的结构化保真</b>：显式要求模型保留用户目标/约束、已确认事实与实体、已失败尝试（防重踩坑）及未完成待办；</li>
 *   <li><b>禁止工具调用</b>：摘要请求传入空工具列表 {@code List.of()}，确保模型仅输出纯文本摘要而不会触发递归工具调用。</li>
 * </ul>
 * </p>
 */
public class LlmSummarizer implements Summarizer {
    /** 构造摘要输入时，单条历史消息文本的最大预览字符数，防止摘要请求本身过长 */
    private static final int MAX_ITEM_PREVIEW_CHARS = 800;

    /** 摘要专用系统提示词：强调结构化保真与简洁密度 */
    private static final String SUMMARIZER_SYSTEM_PROMPT = """
        你是一个专注于 AI Agent 上下文记忆压缩的摘要助手。
        请将“已有历史摘要（如有）”与“新增待压缩对话记录”合并提炼为一份简洁、高密度的中文结构化交接摘要。
        必须严格保留以下 4 类信息（若无则略过，严禁编造）：
        1. 用户核心目标与硬性约束（技术栈、格式、禁止事项等）
        2. 已确认的关键事实、数值、实体名称或工具查询结论
        3. 已尝试过但失败/行不通的路径与原因（避免后续重复踩坑）
        4. 当前进度与尚未完成的待办事项

        输出要求：直接输出分点摘要正文，不要包含多余寒暄，控制在 300 字以内。
        """;

    private final LlmClient llmClient;
    private final AgentLogger logger;

    /**
     * 构建不输出日志的 LLM 摘要压缩器。
     *
     * @param llmClient 用于生成摘要的大模型客户端
     */
    public LlmSummarizer(LlmClient llmClient) {
        this(llmClient, AgentLogger.noop());
    }

    /**
     * 构建带运行日志记录的 LLM 摘要压缩器。
     *
     * @param llmClient 用于生成摘要的大模型客户端
     * @param logger    日志记录器
     */
    public LlmSummarizer(LlmClient llmClient, AgentLogger logger) {
        this.llmClient = Objects.requireNonNull(llmClient, "llmClient must not be null");
        this.logger = logger == null ? AgentLogger.noop() : logger;
    }

    /**
     * 合并旧摘要与待淘汰对话回合，调用大模型生成最新滚动摘要。
     *
     * @param existingSummary 上一轮保留的摘要文本（首次压缩时为 {@code null}）
     * @param evictedMessages 即将从上下文中移出的完整回合消息列表
     * @return 提炼后的摘要正文；若待淘汰列表为空则原样返回旧摘要
     */
    @Override
    public String summarize(String existingSummary, List<Message> evictedMessages) {
        if (evictedMessages == null || evictedMessages.isEmpty()) {
            return existingSummary;
        }

        String userPrompt = buildSummarizationInput(existingSummary, evictedMessages);
        List<Message> promptMessages = List.of(
            Message.system(SUMMARIZER_SYSTEM_PROMPT),
            Message.user(userPrompt)
        );

        logger.info(
            "MEMORY_SUMMARIZE_START",
            "hasExistingSummary=" + (existingSummary != null && !existingSummary.isBlank())
                + " | evictedMessages=" + evictedMessages.size()
        );

        // 传入空工具集合，禁止模型在摘要阶段产生 tool_calls
        LlmResponse response = llmClient.chat(promptMessages, List.of());
        String summary = response.thoughtOrAnswer() == null ? "" : response.thoughtOrAnswer().trim();
        logger.info("MEMORY_SUMMARIZE_DONE", "summaryChars=" + summary.length());
        return summary;
    }

    /**
     * 将旧摘要与待淘汰消息列表序列化为易读的文本流水，供摘要模型提炼。
     */
    static String buildSummarizationInput(String existingSummary, List<Message> evictedMessages) {
        StringBuilder sb = new StringBuilder();
        if (existingSummary != null && !existingSummary.isBlank()) {
            sb.append("### 已有历史摘要\n")
                .append(existingSummary.trim())
                .append("\n\n");
        }
        sb.append("### 新增待压缩对话记录\n");
        for (Message msg : evictedMessages) {
            sb.append('[').append(msg.role()).append("] ");
            String content = msg.content() == null ? "" : msg.content().trim();
            if (!content.isEmpty()) {
                sb.append(abbreviate(content, MAX_ITEM_PREVIEW_CHARS));
            }
            if (!msg.toolCalls().isEmpty()) {
                String calls = msg.toolCalls().stream()
                    .map(LlmSummarizer::formatToolCall)
                    .collect(Collectors.joining("; "));
                if (!content.isEmpty()) {
                    sb.append(' ');
                }
                sb.append("(tool_calls: ").append(calls).append(')');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String formatToolCall(ToolCall call) {
        return call.name() + "(" + abbreviate(String.valueOf(call.arguments()), 200) + ")";
    }

    private static String abbreviate(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...(truncated)";
    }
}
