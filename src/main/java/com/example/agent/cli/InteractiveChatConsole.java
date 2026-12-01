package com.example.agent.cli;

import com.example.agent.agent.AgentStreamListener;
import com.example.agent.agent.ReActAgent;
import com.example.agent.llm.LlmException;
import com.example.agent.log.AgentLogger;
import com.example.agent.memory.Memory;
import com.example.agent.model.AgentResult;
import com.example.agent.model.Message;
import com.example.agent.model.TerminationReason;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.Tool;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Objects;

/**
 * 面向终端用户的自助交互式问答控制台（REPL）。
 * <p>默认开启流式输出，支持实时渲染思考过程、工具调用进度与回答文本增量，
 * 并将用户输入与最终输出精简记录到日志文件中。</p>
 */
public class InteractiveChatConsole {
    private final ReActAgent agent;
    private final BufferedReader reader;
    private final PrintStream out;
    private final AgentLogger logger;
    private boolean showTrace;
    private boolean streaming;

    /**
     * 构建交互式问答控制台（默认开启流式输出且不落盘日志）。
     */
    public InteractiveChatConsole(
        ReActAgent agent,
        InputStream in,
        PrintStream out,
        Charset charset,
        boolean showTrace
    ) {
        this(agent, in, out, charset, showTrace, true, AgentLogger.noop());
    }

    /**
     * 构建交互式问答控制台（默认开启流式输出并注入日志记录器）。
     */
    public InteractiveChatConsole(
        ReActAgent agent,
        InputStream in,
        PrintStream out,
        Charset charset,
        boolean showTrace,
        AgentLogger logger
    ) {
        this(agent, in, out, charset, showTrace, true, logger);
    }

    /**
     * 构建交互式问答控制台。
     *
     * @param agent     ReAct Agent 实例
     * @param in        用户输入流
     * @param out       控制台输出流
     * @param charset   输入流编码
     * @param showTrace 是否展示中间思考与工具调用轨迹
     * @param streaming 是否默认启用流式逐字输出
     * @param logger    关键日志记录器
     */
    public InteractiveChatConsole(
        ReActAgent agent,
        InputStream in,
        PrintStream out,
        Charset charset,
        boolean showTrace,
        boolean streaming,
        AgentLogger logger
    ) {
        this.agent = Objects.requireNonNull(agent, "agent must not be null");
        this.reader = new BufferedReader(new InputStreamReader(Objects.requireNonNull(in), charset));
        this.out = Objects.requireNonNull(out, "out must not be null");
        this.showTrace = showTrace;
        this.streaming = streaming;
        this.logger = logger == null ? AgentLogger.noop() : logger;
    }

    /**
     * 启动交互式问答循环，直到用户输入退出命令或到达输入流末尾。
     */
    public void start() {
        Memory sessionMemory = agent.newMemory();
        printWelcome();

        while (true) {
            out.print("\n你 > ");
            out.flush();

            String line;
            try {
                line = reader.readLine();
            } catch (IOException e) {
                logger.error("CONSOLE_ERROR", e.getMessage());
                out.println("[Error] 读取输入失败: " + e.getMessage());
                break;
            }

            if (line == null) {
                out.println("\n已退出问答会话。");
                break;
            }

            String input = line.trim();
            if (input.isEmpty()) {
                continue;
            }

            if (isExitCommand(input)) {
                out.println("再见！");
                break;
            }
            if (handleSlashCommand(input, sessionMemory)) {
                if ("/reset".equalsIgnoreCase(input)) {
                    sessionMemory = agent.newMemory();
                }
                continue;
            }

            logger.turnSeparator();
            logger.info("USER_INPUT", input);
            executeTurn(input, sessionMemory);
        }
    }

    /**
     * 执行单轮用户提问，捕获模型或工具执行异常并记录结构化输出结果到日志。
     */
    private void executeTurn(String query, Memory sessionMemory) {
        int traceStartIndex = sessionMemory.snapshot().size();
        long turnStartNanos = System.nanoTime();
        try {
            AgentResult result = streaming
                ? executeStreamingTurn(query, sessionMemory)
                : executeSyncTurn(query, sessionMemory, traceStartIndex);
            long elapsedMs = (System.nanoTime() - turnStartNanos) / 1_000_000L;

            logger.info("AGENT_OUTPUT", formatAgentOutputLog(result, elapsedMs));
            if (!result.success()) {
                if (result.reason() == TerminationReason.LOOP_DETECTED) {
                    out.println("[提示] 检测到模型反复调用相同工具（疑似死循环），已中断。可换个问法或输入 /reset 清空上下文。");
                } else {
                    out.println("[提示] 本轮达到最大步数仍未收敛（任务可能较复杂）。可换个问法或输入 /reset 清空上下文。");
                }
            }
        } catch (LlmException e) {
            logger.error("AGENT_ERROR", "LlmException: " + e.getMessage());
            out.println("\n[模型调用失败] " + e.getMessage());
        } catch (Exception e) {
            logger.error("AGENT_ERROR", e.getClass().getSimpleName() + ": " + e.getMessage());
            out.println("\n[执行异常] " + e.getMessage());
        }
    }

    /**
     * 格式化单轮最终输出日志，包含状态、总步数、总耗时及多行缩进后的回答正文。
     */
    private static String formatAgentOutputLog(AgentResult result, long elapsedMs) {
        String answer = result.finalAnswer() == null ? "" : result.finalAnswer().replace("\r\n", "\n").stripTrailing();
        StringBuilder sb = new StringBuilder();
        sb.append("Status : ").append(result.success() ? "SUCCESS" : "ABORTED(" + result.reason() + ")")
            .append(" (steps=").append(result.stepsUsed())
            .append(", elapsed=").append(elapsedMs).append(" ms)")
            .append("\nAnswer : ");
        if (answer.contains("\n")) {
            sb.append('\n').append("  ").append(answer.replace("\n", "\n  "));
        } else {
            sb.append(answer);
        }
        return sb.toString();
    }

    /**
     * 以流式模式执行本轮问答，通过 {@link StreamingPrinter} 实时渲染思考与回答增量。
     */
    private AgentResult executeStreamingTurn(String query, Memory sessionMemory) {
        StreamingPrinter printer = new StreamingPrinter(out, showTrace);
        AgentResult result = agent.runStream(query, sessionMemory, printer);
        printer.finishTurn(result);
        return result;
    }

    /**
     * 以同步模式执行本轮问答，按需打印推理轨迹并在完成后输出最终答案。
     */
    private AgentResult executeSyncTurn(String query, Memory sessionMemory, int traceStartIndex) {
        AgentResult result = agent.run(query, sessionMemory);
        if (showTrace) {
            int safeStartIndex = resolveTurnTraceStart(result.trace(), query, traceStartIndex);
            printTurnTrace(result.trace(), safeStartIndex);
        }
        out.printf("Agent (%d步) > %s%n", result.stepsUsed(), result.finalAnswer());
        return result;
    }

    /**
     * 在发生摘要压缩或滑动窗口裁剪后，定位本轮 USER 消息在最新轨迹中的安全起始下标。
     */
    private static int resolveTurnTraceStart(List<Message> fullTrace, String query, int fallbackIndex) {
        if (fallbackIndex < fullTrace.size()) {
            return fallbackIndex;
        }
        for (int i = fullTrace.size() - 1; i >= 0; i--) {
            Message msg = fullTrace.get(i);
            if (msg.role() == Message.Role.USER && query.equals(msg.content())) {
                return i;
            }
        }
        return 0;
    }

    /**
     * 解析并执行交互终端内置斜杠命令（如 {@code /help}、{@code /tools}、{@code /memory}、{@code /trace}、{@code /stream}、{@code /reset}）。
     *
     * @return 若输入属于斜杠命令并已处理则返回 {@code true}，否则返回 {@code false} 交由 Agent 推理
     */
    private boolean handleSlashCommand(String input, Memory sessionMemory) {
        switch (input.toLowerCase()) {
            case "/help" -> {
                printHelp();
                return true;
            }
            case "/tools" -> {
                out.println("当前已注册工具：");
                for (Tool tool : agent.toolRegistry().allTools()) {
                    out.printf("  - %s: %s%n", tool.name(), tool.description());
                }
                return true;
            }
            case "/memory" -> {
                printMemoryStatus(sessionMemory);
                return true;
            }
            case "/trace" -> {
                showTrace = !showTrace;
                out.println("推理轨迹显示已" + (showTrace ? "开启" : "关闭") + "。");
                return true;
            }
            case "/stream" -> {
                streaming = !streaming;
                out.println("流式输出已" + (streaming ? "开启" : "关闭") + "。");
                return true;
            }
            case "/reset" -> {
                out.println("已清空历史上下文（当前轮次共清理 " + sessionMemory.snapshot().size() + " 条消息）。");
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    /**
     * 展示当前会话记忆的上下文窗口占用、摘要触发水位及历史摘要状态。
     */
    private void printMemoryStatus(Memory sessionMemory) {
        out.println("当前上下文记忆状态：");
        out.printf("  消息条数   : %d / %d%n",
            sessionMemory.snapshot().size(), sessionMemory.config().maxMessages());
        out.printf("  估算 Token : %d / %d（摘要触发水位: %d）%n",
            sessionMemory.estimateTokens(),
            sessionMemory.config().maxTokens(),
            sessionMemory.config().summarizeTriggerTokens());
        out.printf("  工具截断阈值: %d 字符 | 保留近期回合: %d%n",
            sessionMemory.config().maxToolOutputChars(),
            sessionMemory.config().recentTurnsToKeep());
        if (sessionMemory.hasSummary()) {
            out.println("  历史摘要   : 已激活");
            out.println("  摘要内容   : " + sessionMemory.currentSummary());
        } else {
            out.println("  历史摘要   : 尚未触发");
        }
    }

    /**
     * 打印同步模式下本轮新增的推理与工具调用轨迹（跳过当前用户输入及最终答复本身，避免重复刷屏）。
     */
    private void printTurnTrace(List<Message> fullTrace, int fromIndex) {
        if (fromIndex >= fullTrace.size()) {
            return;
        }
        out.println("--- 本轮推理轨迹 ---");
        for (int i = fromIndex; i < fullTrace.size(); i++) {
            Message msg = fullTrace.get(i);
            if (msg.role() == Message.Role.USER) {
                continue;
            }
            if (msg.role() == Message.Role.ASSISTANT && msg.toolCalls().isEmpty()) {
                continue;
            }
            out.printf("  [%s] %s%s%n",
                msg.role(),
                msg.content() == null ? "" : msg.content(),
                msg.toolCalls().isEmpty() ? "" : " | toolCalls=" + msg.toolCalls()
            );
        }
    }

    /** 打印交互终端启动欢迎横幅 */
    private void printWelcome() {
        out.println("====================================================");
        out.println("  Java ReAct Agent 自助问答终端（输入 /help 查看命令）");
        out.println("====================================================");
    }

    /** 打印交互终端支持的内置命令说明 */
    private void printHelp() {
        out.println("可用命令：");
        out.println("  /tools   查看当前 Agent 可调用的工具列表");
        out.println("  /memory  查看当前上下文 Token 占用与历史摘要状态");
        out.println("  /trace   开启/关闭每轮 ReAct 思考与工具调用轨迹");
        out.println("  /stream  开启/关闭实时流式输出");
        out.println("  /reset   清空多轮对话记忆，开启新会话");
        out.println("  /exit    退出问答终端（也可输入 quit / exit）");
    }

    /** 判断用户输入是否为退出终端指令 */
    private static boolean isExitCommand(String input) {
        return "/exit".equalsIgnoreCase(input)
            || "/quit".equalsIgnoreCase(input)
            || "exit".equalsIgnoreCase(input)
            || "quit".equalsIgnoreCase(input);
    }

    /**
     * 将单轮 ReAct 流式事件有序渲染到控制台，避免思考前缀、工具日志与正文增量交错混乱。
     */
    private static final class StreamingPrinter implements AgentStreamListener {
        private final PrintStream out;
        private final boolean showTrace;
        private boolean inReasoningLine;
        private boolean inContentLine;
        private boolean streamedAnyContent;

        private StreamingPrinter(PrintStream out, boolean showTrace) {
            this.out = out;
            this.showTrace = showTrace;
        }

        /** 实时输出模型思考片段，首次进入思考流时自动补齐 {@code [思考] } 前缀 */
        @Override
        public void onReasoningToken(String token) {
            if (!showTrace || token == null || token.isEmpty()) {
                return;
            }
            if (inContentLine) {
                out.println();
                inContentLine = false;
            }
            if (!inReasoningLine) {
                out.print("[思考] ");
                inReasoningLine = true;
            }
            out.print(token);
            out.flush();
        }

        /** 实时输出模型正文回复片段，并在从思考流切换过来时先换行 */
        @Override
        public void onContentToken(String token) {
            if (token == null || token.isEmpty()) {
                return;
            }
            if (inReasoningLine) {
                out.println();
                inReasoningLine = false;
            }
            if (!inContentLine) {
                out.print("Agent > ");
                inContentLine = true;
            }
            out.print(token);
            out.flush();
            streamedAnyContent = true;
        }

        /** 工具开始调用时先结束当前未换行输出，并按需打印调用参数 */
        @Override
        public void onToolStart(int step, ToolCall toolCall) {
            closeOpenLine();
            if (showTrace) {
                out.printf("[工具#%d] 调用 %s(%s)", step, toolCall.name(), toolCall.arguments());
                out.flush();
            }
        }

        /** 工具返回后在同一行末尾追加观察结果与耗时 */
        @Override
        public void onToolResult(int step, ToolCall toolCall, String observation, long elapsedMs) {
            if (showTrace) {
                out.printf(" -> %s (%dms)%n", observation, elapsedMs);
                out.flush();
            }
        }

        /** 收尾当前流式问答回合，确保换行完整并补全未流式输出的最终答案 */
        private void finishTurn(AgentResult result) {
            closeOpenLine();
            // 若某些场景仅有思考文本或未触发正文流式回调，补齐最终答案输出
            if (!streamedAnyContent) {
                out.printf("Agent (%d步) > %s%n", result.stepsUsed(), result.finalAnswer());
            } else if (showTrace) {
                out.printf("[完成: 共%d步]%n", result.stepsUsed());
            }
            out.flush();
        }

        /** 若当前正处于思考或正文未闭合行，输出换行并重置行状态标记 */
        private void closeOpenLine() {
            if (inReasoningLine || inContentLine) {
                out.println();
                inReasoningLine = false;
                inContentLine = false;
            }
        }
    }
}
