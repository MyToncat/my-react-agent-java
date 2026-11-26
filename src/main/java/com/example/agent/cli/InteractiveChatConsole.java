package com.example.agent.cli;

import com.example.agent.agent.AgentStreamListener;
import com.example.agent.agent.ReActAgent;
import com.example.agent.llm.LlmException;
import com.example.agent.log.AgentLogger;
import com.example.agent.memory.Memory;
import com.example.agent.model.AgentResult;
import com.example.agent.model.Message;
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

    public InteractiveChatConsole(
        ReActAgent agent,
        InputStream in,
        PrintStream out,
        Charset charset,
        boolean showTrace
    ) {
        this(agent, in, out, charset, showTrace, true, AgentLogger.noop());
    }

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
                out.println("[提示] 本轮未能在最大步数内收敛，可尝试换个问法或输入 /reset 清空上下文。");
            }
        } catch (LlmException e) {
            logger.error("AGENT_ERROR", "LlmException: " + e.getMessage());
            out.println("\n[模型调用失败] " + e.getMessage());
        } catch (Exception e) {
            logger.error("AGENT_ERROR", e.getClass().getSimpleName() + ": " + e.getMessage());
            out.println("\n[执行异常] " + e.getMessage());
        }
    }

    private static String formatAgentOutputLog(AgentResult result, long elapsedMs) {
        String answer = result.finalAnswer() == null ? "" : result.finalAnswer().replace("\r\n", "\n").stripTrailing();
        StringBuilder sb = new StringBuilder();
        sb.append("Status : ").append(result.success() ? "SUCCESS" : "ABORTED")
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

    private AgentResult executeStreamingTurn(String query, Memory sessionMemory) {
        StreamingPrinter printer = new StreamingPrinter(out, showTrace);
        AgentResult result = agent.runStream(query, sessionMemory, printer);
        printer.finishTurn(result);
        return result;
    }

    private AgentResult executeSyncTurn(String query, Memory sessionMemory, int traceStartIndex) {
        AgentResult result = agent.run(query, sessionMemory);
        if (showTrace) {
            printTurnTrace(result.trace(), traceStartIndex);
        }
        out.printf("Agent (%d步) > %s%n", result.stepsUsed(), result.finalAnswer());
        return result;
    }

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

    private void printWelcome() {
        out.println("====================================================");
        out.println("  Java ReAct Agent 自助问答终端（输入 /help 查看命令）");
        out.println("====================================================");
    }

    private void printHelp() {
        out.println("可用命令：");
        out.println("  /tools   查看当前 Agent 可调用的工具列表");
        out.println("  /trace   开启/关闭每轮 ReAct 思考与工具调用轨迹");
        out.println("  /stream  开启/关闭实时流式输出");
        out.println("  /reset   清空多轮对话记忆，开启新会话");
        out.println("  /exit    退出问答终端（也可输入 quit / exit）");
    }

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

        @Override
        public void onToolStart(int step, ToolCall toolCall) {
            closeOpenLine();
            if (showTrace) {
                out.printf("[工具#%d] 调用 %s(%s)", step, toolCall.name(), toolCall.arguments());
                out.flush();
            }
        }

        @Override
        public void onToolResult(int step, ToolCall toolCall, String observation, long elapsedMs) {
            if (showTrace) {
                out.printf(" -> %s (%dms)%n", observation, elapsedMs);
                out.flush();
            }
        }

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

        private void closeOpenLine() {
            if (inReasoningLine || inContentLine) {
                out.println();
                inReasoningLine = false;
                inContentLine = false;
            }
        }
    }
}
