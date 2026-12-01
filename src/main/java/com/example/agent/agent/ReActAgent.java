package com.example.agent.agent;

import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmResponse;
import com.example.agent.log.AgentLogger;
import com.example.agent.memory.LlmSummarizer;
import com.example.agent.memory.Memory;
import com.example.agent.memory.Summarizer;
import com.example.agent.memory.TokenEstimator;
import com.example.agent.model.AgentResult;
import com.example.agent.model.Message;
import com.example.agent.model.TerminationReason;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.Tool;
import com.example.agent.tool.ToolRegistry;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * ReAct (Reason + Act) 核心循环引擎。
 * <p>通过持续执行「模型推理(Reason) -> 退出判定 -> 工具执行(Act) -> 观察回填(Observe)」闭环，
 * 直到模型产出最终答案或触及最大步数护栏为止。支持同步返回与实时流式回调两种执行方式。</p>
 */
public class ReActAgent {
    private final LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final AgentConfig config;
    private final AgentLogger logger;
    private final Summarizer summarizer;
    private final TokenEstimator tokenEstimator;

    /** 连续重复调用同一工具（相同入参）的最大容忍次数，超过即判定为死循环 */
    private static final int MAX_REPEATED_CALLS = 3;

    /**
     * 构建不启用文件日志的 ReAct Agent 实例（默认使用当前 {@link LlmClient} 执行历史摘要压缩）。
     *
     * @param llmClient    大模型调用客户端
     * @param toolRegistry 工具注册中心
     * @param config       Agent 运行护栏与提示词配置
     */
    public ReActAgent(LlmClient llmClient, ToolRegistry toolRegistry, AgentConfig config) {
        this(llmClient, toolRegistry, config, AgentLogger.noop());
    }

    /**
     * 允许注入 {@link AgentLogger}，仅记录关键的工具调用参数、观察结果、记忆压缩及熔断异常。
     */
    public ReActAgent(
        LlmClient llmClient,
        ToolRegistry toolRegistry,
        AgentConfig config,
        AgentLogger logger
    ) {
        this(
            llmClient,
            toolRegistry,
            config,
            logger,
            new LlmSummarizer(Objects.requireNonNull(llmClient, "llmClient must not be null"), logger),
            TokenEstimator.defaultHeuristic()
        );
    }

    /**
     * 全参数构造方法：允许自定义历史摘要压缩器（{@link Summarizer}）与 Token 估算器（{@link TokenEstimator}）。
     *
     * @param llmClient      大模型调用客户端
     * @param toolRegistry   工具注册中心
     * @param config         Agent 运行护栏与分层记忆配置
     * @param logger         日志记录器
     * @param summarizer     历史摘要压缩器（传 {@code null} 则禁用摘要压缩，仅保留滑动窗口裁剪）
     * @param tokenEstimator Token 估算器（传 {@code null} 时使用默认启发式估算）
     */
    public ReActAgent(
        LlmClient llmClient,
        ToolRegistry toolRegistry,
        AgentConfig config,
        AgentLogger logger,
        Summarizer summarizer,
        TokenEstimator tokenEstimator
    ) {
        this.llmClient = Objects.requireNonNull(llmClient, "llmClient must not be null");
        this.toolRegistry = Objects.requireNonNull(toolRegistry, "toolRegistry must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.logger = logger == null ? AgentLogger.noop() : logger;
        this.summarizer = summarizer;
        this.tokenEstimator = tokenEstimator == null ? TokenEstimator.defaultHeuristic() : tokenEstimator;
    }

    /**
     * 创建一个与当前 Agent 分层记忆配置匹配的新会话记忆（含工具截断、摘要压缩与滑动窗口）。
     */
    public Memory newMemory() {
        return new Memory(
            config.systemPrompt(),
            config.memoryConfig(),
            summarizer,
            tokenEstimator,
            logger
        );
    }

    /**
     * 同步执行单轮无状态 ReAct 问答。
     */
    public AgentResult run(String userQuery) {
        return executeLoop(userQuery, newMemory(), false, AgentStreamListener.noop());
    }

    /**
     * 在指定 {@link Memory} 中同步执行一轮 ReAct 问答。
     */
    public AgentResult run(String userQuery, Memory memory) {
        return executeLoop(userQuery, memory, false, AgentStreamListener.noop());
    }

    /**
     * 流式执行单轮无状态 ReAct 问答，并实时通过 {@link AgentStreamListener} 输出增量文本与工具事件。
     */
    public AgentResult runStream(String userQuery, AgentStreamListener listener) {
        return executeLoop(userQuery, newMemory(), true, listener);
    }

    /**
     * 在指定 {@link Memory} 中流式执行一轮 ReAct 问答，保留多轮对话上下文。
     */
    public AgentResult runStream(String userQuery, Memory memory, AgentStreamListener listener) {
        return executeLoop(userQuery, memory, true, listener);
    }

    /**
     * 执行 ReAct 核心推理-行动循环（支持同步与流式两种模式）。
     *
     * @param userQuery 用户本轮提问
     * @param memory    会话上下文记忆
     * @param streaming 是否启用流式推理与回调
     * @param listener  流式事件监听器
     * @return 本轮执行结果与消息轨迹
     */
    private AgentResult executeLoop(
        String userQuery,
        Memory memory,
        boolean streaming,
        AgentStreamListener listener
    ) {
        if (userQuery == null || userQuery.isBlank()) {
            throw new IllegalArgumentException("userQuery must not be blank");
        }
        Objects.requireNonNull(memory, "memory must not be null");
        AgentStreamListener safeListener = listener == null ? AgentStreamListener.noop() : listener;

        memory.add(Message.user(userQuery));
        LoopGuard loopGuard = new LoopGuard(MAX_REPEATED_CALLS);

        for (int step = 1; step <= config.maxSteps(); step++) {
            List<Message> contextSnapshot = memory.snapshot();
            Collection<Tool> availableTools = toolRegistry.allTools();
            logger.info(
                "AGENT_STEP",
                String.format("Step %d/%d | phase=REASON | mode=%s | messages=%d | estTokens=%d | tools=%d",
                    step, config.maxSteps(), streaming ? "stream" : "sync",
                    contextSnapshot.size(), memory.estimateTokens(), availableTools.size())
            );

            // 1. Reason: 根据模式选择流式或同步请求大模型
            LlmResponse response = streaming
                ? llmClient.chatStream(contextSnapshot, availableTools, safeListener)
                : llmClient.chat(contextSnapshot, availableTools);
            memory.add(Message.assistant(response.thoughtOrAnswer(), response.toolCalls()));

            // 2. Exit Check: 无工具调用表示模型已完成推理并给出最终答案
            if (!response.hasToolCalls()) {
                return new AgentResult(response.thoughtOrAnswer(), step, TerminationReason.CONVERGED, memory.snapshot());
            }

            // 3. Act & Observe: 执行工具，并格式化记录「工具入参 -> 观察结果」
            for (ToolCall call : response.toolCalls()) {
                // 3.1 原地打转检测：连续重复调用同一工具（相同入参）即判定为死循环
                if (loopGuard.isStuck(call)) {
                    String abortAnswer = "Detected repeated call to tool '" + call.name()
                        + "' (" + MAX_REPEATED_CALLS + " consecutive times) — likely an infinite loop.";
                    logger.warn("REACT_LOOP_DETECTED", "stepsUsed=" + step + " | " + abortAnswer);
                    return new AgentResult(abortAnswer, step, TerminationReason.LOOP_DETECTED, memory.snapshot());
                }
                safeListener.onToolStart(step, call);
                long toolStartNanos = System.nanoTime();
                String observation = toolRegistry.executeSafely(call.name(), call.arguments());
                long elapsedMs = (System.nanoTime() - toolStartNanos) / 1_000_000L;

                logger.info("TOOL_CALL", formatToolCallLog(step, call, observation, elapsedMs));
                safeListener.onToolResult(step, call, observation, elapsedMs);
                memory.add(Message.toolResult(call.id(), observation));
            }
        }

        // 4. Guardrail: 达到最大步数上限强制熔断
        String abortAnswer = "Reached max steps (" + config.maxSteps() + ") without a final answer.";
        logger.warn("REACT_MAX_STEPS", "stepsUsed=" + config.maxSteps() + " | " + abortAnswer);
        return new AgentResult(abortAnswer, config.maxSteps(), TerminationReason.MAX_STEPS, memory.snapshot());
    }

    /**
     * 将单次工具调用的步数、入参、观察结果及耗时格式化为结构化多行日志文本。
     */
    private static String formatToolCallLog(int step, ToolCall call, String observation, long elapsedMs) {
        String argsText = formatArguments(call.arguments());
        String obsText = (observation == null || observation.isEmpty()) ? "<empty>" : observation;
        StringBuilder sb = new StringBuilder();
        sb.append("Step       : ").append(step)
            .append("\nTool       : ").append(call.name());
        if (call.id() != null && !call.id().isBlank()) {
            sb.append(" (id=").append(call.id()).append(')');
        }
        sb.append("\nArguments  : ").append(argsText)
            .append("\nObservation: ");
        if (obsText.contains("\n")) {
            // 多行观察结果换行并缩进，保持日志块对齐可读
            sb.append('\n').append("  ").append(obsText.replace("\r\n", "\n").replace("\n", "\n  "));
        } else {
            sb.append(obsText);
        }
        sb.append("\nDuration   : ").append(elapsedMs).append(" ms");
        return sb.toString();
    }

    /**
     * 按参数名字典序稳定序列化工具入参 Map，便于日志排查与测试断言。
     */
    private static String formatArguments(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return "{}";
        }
        return arguments.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(e -> "\"" + e.getKey() + "\": " + formatArgValue(e.getValue()))
            .collect(Collectors.joining(", ", "{", "}"));
    }

    /**
     * 格式化单个工具参数值，对字符串中的反斜杠与双引号做转义。
     */
    private static String formatArgValue(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String s) {
            return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return String.valueOf(value);
    }

    /**
     * 返回当前装配的工具注册中心，便于交互控制台展示可用工具列表。
     */
    public ToolRegistry toolRegistry() {
        return toolRegistry;
    }
}
