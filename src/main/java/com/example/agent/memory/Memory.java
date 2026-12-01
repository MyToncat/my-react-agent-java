package com.example.agent.memory;

import com.example.agent.log.AgentLogger;
import com.example.agent.model.Message;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 分层上下文记忆管理器：统一协调「超长工具返回截断 + 历史摘要压缩（Summarization）+ 滑动窗口裁剪（Sliding Window）」。
 * <p>上下文消息队列内部结构始终保持如下有序布局：
 * <pre>
 * [0] (可选) 主 SYSTEM 提示词          —— 永久保护，绝不淘汰
 * [1] (可选) [历史对话摘要] SYSTEM 消息 —— 由早期完整回合滚动压缩而来
 * [2..N]    近期热窗口对话原文          —— 按完整回合保留最近轮次，保证推理精度
 * </pre>
 * </p>
 * <p>每次调用 {@link #add(Message)} 时按三道防线依次处理：
 * <ol>
 *   <li><b>工具输出截断</b>：超出 {@link MemoryConfig#maxToolOutputChars()} 的 {@code TOOL} 观察结果仅保留头尾，防止单步撑爆上下文；</li>
 *   <li><b>历史摘要压缩</b>：当估算 Token 达到 {@link MemoryConfig#summarizeTriggerTokens()}（或消息条数超出上限）
 *       且历史回合数大于 {@link MemoryConfig#recentTurnsToKeep()} 时，按完整 {@code USER} 回合切分出早期对话，
 *       调用 {@link Summarizer} 滚动生成摘要插在主 {@code SYSTEM} 之后，并移除被压缩的原消息；</li>
 *   <li><b>滑动窗口硬兜底</b>：若未配置摘要器、摘要失败或热窗口本身仍超出 {@link MemoryConfig#maxTokens()} /
 *       {@link MemoryConfig#maxMessages()}，则从热窗口头部安全淘汰最老消息，并连带清理孤立 {@code TOOL} 消息，
 *       确保始终符合大模型协议且绝不越界。</li>
 * </ol>
 * </p>
 */
public class Memory {
    /** 插入在主 SYSTEM 提示词之后的历史摘要消息前缀标识 */
    public static final String SUMMARY_PREFIX = "[历史对话摘要]\n";

    private final List<Message> messages = new ArrayList<>();
    private final MemoryConfig config;
    private final Summarizer summarizer;
    private final TokenEstimator tokenEstimator;
    private final AgentLogger logger;
    private final boolean hasSystemPrompt;

    private boolean hasSummary;
    private String currentSummary;

    /**
     * 兼容旧版构造方法：仅按消息条数做滑动窗口裁剪（不启用 Token 截断与摘要压缩）。
     *
     * @param systemPrompt 可选的系统提示词，非空时将固定置于消息队列首位
     * @param maxMessages  允许保留的最大消息条数（至少为 2）
     */
    public Memory(String systemPrompt, int maxMessages) {
        this(systemPrompt, MemoryConfig.withMaxMessages(maxMessages), null, TokenEstimator.defaultHeuristic(), AgentLogger.noop());
    }

    /**
     * 使用指定记忆配置初始化记忆容器（不注入摘要器，仅启用 Token/条数滑动窗口与工具截断）。
     *
     * @param systemPrompt 可选的系统提示词
     * @param config       分层记忆配置
     */
    public Memory(String systemPrompt, MemoryConfig config) {
        this(systemPrompt, config, null, TokenEstimator.defaultHeuristic(), AgentLogger.noop());
    }

    /**
     * 使用指定记忆配置与历史摘要器初始化记忆容器（使用默认启发式 Token 估算器）。
     *
     * @param systemPrompt 可选的系统提示词
     * @param config       分层记忆配置
     * @param summarizer   历史摘要压缩器；传 {@code null} 表示仅使用滑动窗口裁剪
     */
    public Memory(String systemPrompt, MemoryConfig config, Summarizer summarizer) {
        this(systemPrompt, config, summarizer, TokenEstimator.defaultHeuristic(), AgentLogger.noop());
    }

    /**
     * 全参数构造方法：支持注入自定义记忆配置、摘要器、Token 估算器与日志记录器。
     *
     * @param systemPrompt   可选的系统提示词，非空时固定置于下标 {@code 0}
     * @param config         分层记忆配置（必填）
     * @param summarizer     历史摘要压缩器（可选；为 {@code null} 时降级为纯滑动窗口模式）
     * @param tokenEstimator 上下文 Token 估算器（可选；为 {@code null} 时使用默认启发式估算）
     * @param logger         运行日志记录器（可选）
     */
    public Memory(
        String systemPrompt,
        MemoryConfig config,
        Summarizer summarizer,
        TokenEstimator tokenEstimator,
        AgentLogger logger
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.summarizer = summarizer;
        this.tokenEstimator = tokenEstimator == null ? TokenEstimator.defaultHeuristic() : tokenEstimator;
        this.logger = logger == null ? AgentLogger.noop() : logger;

        if (systemPrompt != null && !systemPrompt.isBlank()) {
            this.messages.add(Message.system(systemPrompt));
            this.hasSystemPrompt = true;
        } else {
            this.hasSystemPrompt = false;
        }
    }

    /**
     * 追加一条新消息，依次执行「超长工具返回截断 -> 历史摘要压缩 -> 滑动窗口硬兜底」。
     *
     * @param message 待追加的对话消息
     */
    public void add(Message message) {
        Objects.requireNonNull(message, "message must not be null");
        Message normalized = truncateToolOutputIfNeeded(message);
        messages.add(normalized);

        // 先尝试按完整回合进行语义摘要压缩，释放历史空间
        summarizeIfNeeded();
        // 再执行滑动窗口硬上限兜底（同时约束消息条数与估算 Token 数）
        trimBySlidingWindow();
    }

    /**
     * 返回当前上下文消息的只读快照，防止外部直接修改内部队列。
     */
    public List<Message> snapshot() {
        return Collections.unmodifiableList(new ArrayList<>(messages));
    }

    /**
     * 估算当前上下文消息列表占用的总 Token 数。
     */
    public int estimateTokens() {
        return tokenEstimator.estimate(messages);
    }

    /**
     * 当前上下文中是否已包含由历史回合压缩生成的摘要消息。
     */
    public boolean hasSummary() {
        return hasSummary;
    }

    /**
     * 返回最近一次压缩生成的历史摘要正文；尚未触发压缩时返回 {@code null}。
     */
    public String currentSummary() {
        return currentSummary;
    }

    /**
     * 返回当前生效的分层记忆配置。
     */
    public MemoryConfig config() {
        return config;
    }

    /**
     * 第一道防线：对超长 {@link Message.Role#TOOL} 观察结果执行头尾保留截断。
     * <p>保留前 60%（通常包含标题/主数据）与后 40%（通常包含末尾总结或报错根因），
     * 中间插入明确的截断提示，让大模型知道内容被省略并在需要时缩小参数重查。</p>
     */
    private Message truncateToolOutputIfNeeded(Message message) {
        if (message.role() != Message.Role.TOOL || message.content() == null) {
            return message;
        }
        String content = message.content();
        int maxChars = config.maxToolOutputChars();
        if (content.length() <= maxChars) {
            return message;
        }

        int totalLen = content.length();
        // 先用总长度位数估算提示标记长度，确保最终拼接后的文本长度严格 <= maxChars
        String probeMarker = formatTruncateMarker(totalLen);
        String truncated;
        if (maxChars <= probeMarker.length() + 10) {
            truncated = content.substring(0, maxChars);
        } else {
            int keepBudget = maxChars - probeMarker.length();
            int omitted = totalLen - keepBudget;
            String marker = formatTruncateMarker(omitted);
            int headLen = (int) Math.ceil(keepBudget * 0.6d);
            int tailLen = keepBudget - headLen;
            truncated = content.substring(0, headLen) + marker + content.substring(totalLen - tailLen);
        }

        logger.info(
            "MEMORY_TOOL_TRUNCATE",
            "toolCallId=" + message.toolCallId()
                + " | originalChars=" + totalLen
                + " | keptChars=" + truncated.length()
        );
        return Message.toolResult(message.toolCallId(), truncated);
    }

    private static String formatTruncateMarker(int omittedChars) {
        return "\n...[已截断中间 " + omittedChars + " 字符]...\n";
    }

    /**
     * 第二道防线：当达到摘要触发水位线时，按完整 {@code USER} 回合切分出早期对话并压缩为摘要。
     * <p>关键设计：
     * <ul>
     *   <li>严格以 {@link Message.Role#USER} 作为新回合边界，绝不把一次 {@code USER -> ASSISTANT -> TOOL} 推理拆散；</li>
     *   <li>强制保留最近 {@link MemoryConfig#recentTurnsToKeep()} 个完整回合原文，保证当前推理精度；</li>
     *   <li>摘要器异常时捕获错误并安全降级到滑动窗口硬裁剪，避免因摘要失败中断主流程。</li>
     * </ul>
     * </p>
     */
    private void summarizeIfNeeded() {
        if (summarizer == null) {
            return;
        }
        int currentTokens = estimateTokens();
        boolean overTriggerTokens = currentTokens > config.summarizeTriggerTokens();
        boolean overMaxMessages = messages.size() > config.maxMessages();
        if (!overTriggerTokens && !overMaxMessages) {
            return;
        }

        int historyStart = historyStartIndex();
        List<Integer> turnStarts = findTurnStartIndices(historyStart);
        // 若当前完整回合数不超过“需原样保留的最近回合数”，说明没有早期回合可剥离压缩，交由滑动窗口兜底
        if (turnStarts.size() <= config.recentTurnsToKeep()) {
            return;
        }

        int splitTurnIdx = turnStarts.size() - config.recentTurnsToKeep();
        int splitMessageIdx = turnStarts.get(splitTurnIdx);
        if (splitMessageIdx <= historyStart) {
            return;
        }

        List<Message> evictedMessages = List.copyOf(messages.subList(historyStart, splitMessageIdx));
        String newSummary;
        try {
            newSummary = summarizer.summarize(currentSummary, evictedMessages);
        } catch (Exception e) {
            // 摘要失败绝不允许拖垮主 Agent 对话，记录告警后回退到滑动窗口裁剪
            logger.warn("MEMORY_SUMMARIZE_ERROR", "Fallback to sliding window: " + e.getMessage());
            return;
        }

        if (newSummary == null || newSummary.isBlank()) {
            return;
        }

        String normalizedSummary = newSummary.trim();
        // 1. 先移除被压缩掉的早期原始回合消息（从后往前或 subList.clear）
        messages.subList(historyStart, splitMessageIdx).clear();

        // 2. 在主 SYSTEM 提示词之后插入或原地更新唯一的 [历史对话摘要] 消息
        Message summaryMessage = Message.system(SUMMARY_PREFIX + normalizedSummary);
        int summaryIdx = summarySlotIndex();
        if (hasSummary) {
            messages.set(summaryIdx, summaryMessage);
        } else {
            messages.add(summaryIdx, summaryMessage);
            hasSummary = true;
        }
        currentSummary = normalizedSummary;

        logger.info(
            "MEMORY_SUMMARIZED",
            "evictedMessages=" + evictedMessages.size()
                + " | beforeTokens=" + currentTokens
                + " | afterTokens=" + estimateTokens()
                + " | remainingMessages=" + messages.size()
        );
    }

    /**
     * 第三道防线：按滑动窗口（Sliding Window）同时守护 {@code maxMessages} 与 {@code maxTokens} 硬上限。
     * <p>淘汰顺序：
     * <ol>
     *   <li>优先从历史区头部（主 SYSTEM 与摘要之后）逐条淘汰最老消息；</li>
     *   <li>若淘汰了带工具调用的 {@code ASSISTANT} 消息，连带清除紧随其后的孤立 {@code TOOL} 消息；</li>
     *   <li>仅当热窗口只剩最后 1 条最新消息仍超标时，才作为最终妥协移除 {@code SUMMARY} 槽位，但始终保留主 {@code SYSTEM} 与最新消息。</li>
     * </ol>
     * </p>
     */
    private void trimBySlidingWindow() {
        int removedCount = 0;
        while (messages.size() > config.maxMessages() || estimateTokens() > config.maxTokens()) {
            int historyStart = historyStartIndex();
            // 只要热窗口中还有“除最新一条消息之外”的更早消息，就优先淘汰热窗口最老记录
            if (historyStart < messages.size() - 1) {
                messages.remove(historyStart);
                removedCount++;

                // 清理因上游 ASSISTANT 被淘汰而失去归属的孤立 TOOL 观察消息，保证协议合法
                while (historyStart < messages.size()
                    && messages.get(historyStart).role() == Message.Role.TOOL) {
                    messages.remove(historyStart);
                    removedCount++;
                }
            } else if (hasSummary && messages.size() > (hasSystemPrompt ? 2 : 1)) {
                // 极端兜底：历史只剩最新一条消息但加上摘要依然超预算，丢弃旧摘要以保住当前提问与主 SYSTEM
                messages.remove(summarySlotIndex());
                hasSummary = false;
                currentSummary = null;
                removedCount++;
            } else {
                // 仅剩主 SYSTEM + 最新一条消息（或单条消息），停止淘汰以防破坏基础指令
                break;
            }
        }

        if (removedCount > 0) {
            logger.info(
                "MEMORY_SLIDING_TRIM",
                "removedMessages=" + removedCount
                    + " | remainingMessages=" + messages.size()
                    + " | estimatedTokens=" + estimateTokens()
            );
        }
    }

    /**
     * 扫描历史区中每个完整对话回合的起始下标。
     * <p>以每次 {@link Message.Role#USER} 出现作为新回合起点；若历史区最前面存在非 USER 的孤立消息，也纳入首个区间以便被一并淘汰。</p>
     */
    private List<Integer> findTurnStartIndices(int historyStart) {
        List<Integer> turnStarts = new ArrayList<>();
        for (int i = historyStart; i < messages.size(); i++) {
            if (messages.get(i).role() == Message.Role.USER) {
                turnStarts.add(i);
            }
        }
        if (historyStart < messages.size() && (turnStarts.isEmpty() || turnStarts.get(0) > historyStart)) {
            turnStarts.add(0, historyStart);
        }
        return turnStarts;
    }

    /** 返回历史摘要消息应当存放的槽位下标（位于主 SYSTEM 之后） */
    private int summarySlotIndex() {
        return hasSystemPrompt ? 1 : 0;
    }

    /** 返回常规热窗口对话消息的起始下标（跳过主 SYSTEM 与已存在的摘要消息） */
    private int historyStartIndex() {
        return summarySlotIndex() + (hasSummary ? 1 : 0);
    }
}
