package com.example.agent.agent;

import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmResponse;
import com.example.agent.log.AgentLogger;
import com.example.agent.memory.Memory;
import com.example.agent.model.AgentResult;
import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.ToolRegistry;
import java.util.Objects;

/**
 * ReAct (Reason + Act) 核心循环引擎。
 * <p>通过持续执行「模型推理(Reason) -> 退出判定 -> 工具执行(Act) -> 观察回填(Observe)」闭环，
 * 直到模型产出最终答案或触及最大步数护栏为止。同时支持单轮无状态执行与多轮会话记忆复用。</p>
 */
public class ReActAgent {
    private final LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final AgentConfig config;
    private final AgentLogger logger;

    public ReActAgent(LlmClient llmClient, ToolRegistry toolRegistry, AgentConfig config) {
        this(llmClient, toolRegistry, config, AgentLogger.noop());
    }

    /**
     * 允许注入 {@link AgentLogger}，用于记录推理步骤、工具输入输出及耗时指标。
     */
    public ReActAgent(
        LlmClient llmClient,
        ToolRegistry toolRegistry,
        AgentConfig config,
        AgentLogger logger
    ) {
        this.llmClient = Objects.requireNonNull(llmClient, "llmClient must not be null");
        this.toolRegistry = Objects.requireNonNull(toolRegistry, "toolRegistry must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.logger = logger == null ? AgentLogger.noop() : logger;
    }

    /**
     * 创建一个与当前 Agent 配置匹配的全新会话记忆，用于多轮连续问答。
     */
    public Memory newMemory() {
        return new Memory(config.systemPrompt(), config.maxMemoryMessages());
    }

    /**
     * 针对单个用户请求启动一次独立的无状态 ReAct 执行会话。
     *
     * @param userQuery 用户输入的问题或任务描述
     * @return 包含执行状态、最终回答及完整消息轨迹的结果对象
     */
    public AgentResult run(String userQuery) {
        return run(userQuery, newMemory());
    }

    /**
     * 在指定的 {@link Memory} 会话上下文中执行一轮 ReAct 问答，保留历史多轮对话记忆。
     *
     * @param userQuery 本轮用户输入的问题
     * @param memory    会话记忆实例（由调用方跨轮次复用）
     * @return 本轮执行状态、最终回答及当前窗口内的消息轨迹
     */
    public AgentResult run(String userQuery, Memory memory) {
        if (userQuery == null || userQuery.isBlank()) {
            throw new IllegalArgumentException("userQuery must not be blank");
        }
        Objects.requireNonNull(memory, "memory must not be null");

        long turnStartNanos = System.nanoTime();
        logger.info("REACT_START", "query=" + userQuery + " | contextMessages=" + memory.snapshot().size());
        memory.add(Message.user(userQuery));

        for (int step = 1; step <= config.maxSteps(); step++) {
            logger.info("REACT_STEP", "step=" + step + "/" + config.maxSteps());

            // 1. Reason: 将当前上下文与可用工具传给大模型，获取思考过程及动作决策
            LlmResponse response = llmClient.chat(memory.snapshot(), toolRegistry.allTools());
            memory.add(Message.assistant(response.thoughtOrAnswer(), response.toolCalls()));
            logger.info(
                "LLM_DECISION",
                "step=" + step
                    + " | hasToolCalls=" + response.hasToolCalls()
                    + " | toolCallsCount=" + response.toolCalls().size()
                    + " | content=" + response.thoughtOrAnswer()
            );

            // 2. Exit Check: 若模型未发起任何工具调用，说明已收敛得到 Final Answer
            if (!response.hasToolCalls()) {
                long elapsedMs = (System.nanoTime() - turnStartNanos) / 1_000_000L;
                logger.info(
                    "REACT_COMPLETE",
                    "success=true | stepsUsed=" + step
                        + " | elapsedMs=" + elapsedMs
                        + " | finalAnswer=" + response.thoughtOrAnswer()
                );
                return new AgentResult(true, response.thoughtOrAnswer(), step, memory.snapshot());
            }

            // 3. Act & Observe: 逐个执行工具调用，并将结果（含异常文本）写回上下文
            for (ToolCall call : response.toolCalls()) {
                long toolStartNanos = System.nanoTime();
                logger.info(
                    "TOOL_INPUT",
                    "id=" + call.id() + " | name=" + call.name() + " | arguments=" + call.arguments()
                );

                String observation = toolRegistry.executeSafely(call.name(), call.arguments());
                long toolElapsedMs = (System.nanoTime() - toolStartNanos) / 1_000_000L;

                logger.info(
                    "TOOL_OUTPUT",
                    "id=" + call.id()
                        + " | name=" + call.name()
                        + " | elapsedMs=" + toolElapsedMs
                        + " | observation=" + observation
                );
                memory.add(Message.toolResult(call.id(), observation));
            }
        }

        // 4. Guardrail: 达到最大步数上限仍未结束时强制熔断，避免无限调用工具
        long elapsedMs = (System.nanoTime() - turnStartNanos) / 1_000_000L;
        String abortAnswer = "Reached max steps (" + config.maxSteps() + ") without a final answer.";
        logger.warn(
            "REACT_MAX_STEPS",
            "success=false | stepsUsed=" + config.maxSteps()
                + " | elapsedMs=" + elapsedMs
                + " | message=" + abortAnswer
        );
        return new AgentResult(false, abortAnswer, config.maxSteps(), memory.snapshot());
    }

    /**
     * 返回当前装配的工具注册中心，便于交互控制台展示可用工具列表。
     */
    public ToolRegistry toolRegistry() {
        return toolRegistry;
    }
}
