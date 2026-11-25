package com.example.agent.cli;

import com.example.agent.agent.ReActAgent;
import com.example.agent.llm.LlmException;
import com.example.agent.log.AgentLogger;
import com.example.agent.memory.Memory;
import com.example.agent.model.AgentResult;
import com.example.agent.model.Message;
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
 * <p>支持多轮连续对话、指令控制（重置记忆、查看工具、开关推理轨迹、退出），
 * 并对单轮模型异常做隔离提示，同时将全部用户输入与控制台输出写入日志。</p>
 */
public class InteractiveChatConsole {
    private final ReActAgent agent;
    private final BufferedReader reader;
    private final PrintStream out;
    private final AgentLogger logger;
    private boolean showTrace;

    /**
     * 使用指定输入输出流构建交互控制台（不额外落盘文件日志的重载，便于精简调用与兼容单测）。
     */
    public InteractiveChatConsole(
        ReActAgent agent,
        InputStream in,
        PrintStream out,
        Charset charset,
        boolean showTrace
    ) {
        this(agent, in, out, charset, showTrace, AgentLogger.noop());
    }

    /**
     * 使用指定输入输出流和 {@link AgentLogger} 构建交互控制台。
     *
     * @param agent     ReAct Agent 实例
     * @param in        用户输入流
     * @param out       控制台输出流
     * @param charset   输入流编码（Windows 终端与 UTF-8 流可按需传入）
     * @param showTrace 是否默认展示每轮思考与工具调用轨迹
     * @param logger    会话日志记录器，记录每次用户输入与输出
     */
    public InteractiveChatConsole(
        ReActAgent agent,
        InputStream in,
        PrintStream out,
        Charset charset,
        boolean showTrace,
        AgentLogger logger
    ) {
        this.agent = Objects.requireNonNull(agent, "agent must not be null");
        this.reader = new BufferedReader(new InputStreamReader(Objects.requireNonNull(in), charset));
        this.out = Objects.requireNonNull(out, "out must not be null");
        this.showTrace = showTrace;
        this.logger = logger == null ? AgentLogger.noop() : logger;
    }

    /**
     * 启动交互式问答循环，直到用户输入退出命令（{@code /exit}、{@code /quit}、{@code exit}、{@code quit}）或到达输入流末尾。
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
                logger.error("CONSOLE_INPUT_ERR", e.getMessage());
                out.println("[Error] 读取输入失败: " + e.getMessage());
                break;
            }

            // 输入流结束（如 Ctrl+Z / Ctrl+D 或管道结束）时优雅退出
            if (line == null) {
                logger.info("CONSOLE_EOF", "Input stream closed, exiting session.");
                out.println("\n已退出问答会话。");
                break;
            }

            String input = line.trim();
            if (input.isEmpty()) {
                continue;
            }

            logger.info("USER_INPUT", input);

            // 处理内置控制台命令
            if (isExitCommand(input)) {
                logger.info("AGENT_OUTPUT", "会话结束：再见！");
                out.println("再见！");
                break;
            }
            if (handleSlashCommand(input, sessionMemory)) {
                if ("/reset".equalsIgnoreCase(input)) {
                    sessionMemory = agent.newMemory();
                }
                continue;
            }

            // 执行一轮 ReAct 问答并保留多轮上下文
            executeTurn(input, sessionMemory);
        }
    }

    private void executeTurn(String query, Memory sessionMemory) {
        int traceStartIndex = sessionMemory.snapshot().size();
        try {
            AgentResult result = agent.run(query, sessionMemory);
            if (showTrace) {
                printTurnTrace(result.trace(), traceStartIndex);
            }
            String formattedOutput = String.format("Agent (%d步) > %s", result.stepsUsed(), result.finalAnswer());
            out.println(formattedOutput);
            logger.info("AGENT_OUTPUT", "success=" + result.success() + " | " + formattedOutput);
            if (!result.success()) {
                out.println("[提示] 本轮未能在最大步数内收敛，可尝试换个问法或输入 /reset 清空上下文。");
            }
        } catch (LlmException e) {
            logger.error("AGENT_ERROR", "LlmException: " + e.getMessage());
            out.println("[模型调用失败] " + e.getMessage());
        } catch (Exception e) {
            logger.error("AGENT_ERROR", e.getClass().getSimpleName() + ": " + e.getMessage());
            out.println("[执行异常] " + e.getMessage());
        }
    }

    private boolean handleSlashCommand(String input, Memory sessionMemory) {
        switch (input.toLowerCase()) {
            case "/help" -> {
                printHelp();
                logger.info("COMMAND_OUTPUT", "Executed /help");
                return true;
            }
            case "/tools" -> {
                out.println("当前已注册工具：");
                for (Tool tool : agent.toolRegistry().allTools()) {
                    out.printf("  - %s: %s%n", tool.name(), tool.description());
                }
                logger.info("COMMAND_OUTPUT", "Executed /tools, count=" + agent.toolRegistry().allTools().size());
                return true;
            }
            case "/trace" -> {
                showTrace = !showTrace;
                String msg = "推理轨迹显示已" + (showTrace ? "开启" : "关闭") + "。";
                out.println(msg);
                logger.info("COMMAND_OUTPUT", msg);
                return true;
            }
            case "/reset" -> {
                String msg = "已清空历史上下文（当前轮次共清理 " + sessionMemory.snapshot().size() + " 条消息）。";
                out.println(msg);
                logger.info("COMMAND_OUTPUT", msg);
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
            // 用户刚输入的问题与最终回答由主输出打印，这里重点呈现中间 Thought / ToolCall / Observation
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
        out.println("  /reset   清空多轮对话记忆，开启新会话");
        out.println("  /exit    退出问答终端（也可输入 quit / exit）");
    }

    private static boolean isExitCommand(String input) {
        return "/exit".equalsIgnoreCase(input)
            || "/quit".equalsIgnoreCase(input)
            || "exit".equalsIgnoreCase(input)
            || "quit".equalsIgnoreCase(input);
    }
}
