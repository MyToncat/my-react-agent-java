package com.example.agent;

import com.example.agent.agent.AgentConfig;
import com.example.agent.agent.ReActAgent;
import com.example.agent.cli.InteractiveChatConsole;
import com.example.agent.config.DotEnvLoader;
import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmConfig;
import com.example.agent.llm.OpenAiCompatibleLlmClient;
import com.example.agent.log.AgentLogger;
import com.example.agent.tool.BuiltinTools;
import com.example.agent.tool.ToolRegistry;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Java ReAct Agent 启动入口。
 * <p>仅提供面向真实大模型（如 {@code deepseek-flash}）的交互式自助问答终端（默认开启流式输出），
 * 自动从 {@code .env} 配置文件或系统环境变量加载 Token 与模型配置；
 * 运行期间会在当前工作目录下以 UTF-8 编码和追加模式写入日志文件（{@code react-agent.log}）。</p>
 */
public class Main {
    /** 未配置模型名时使用的默认模型标识 */
    private static final String DEFAULT_MODEL = "deepseek-flash";
    /** 允许通过 JVM 启动参数显式覆盖控制台字符集 */
    private static final String CONSOLE_CHARSET_PROPERTY = "agent.console.charset";

    /**
     * 程序入口：初始化 UTF-8 控制台输出、加载模型配置并启动交互式 ReAct 问答循环。
     *
     * @param args 命令行启动参数（当前未使用）
     */
    public static void main(String[] args) {
        // 统一绑定标准输出与标准错误流编码，避免跨平台终端中文乱码
        Charset consoleCharset = resolveConsoleCharset();
        PrintStream out = new PrintStream(System.out, true, consoleCharset);
        System.setOut(out);
        System.setErr(new PrintStream(System.err, true, consoleCharset));

        // 优先加载 .env 文件（若存在），再结合环境变量构建 LLM 配置
        DotEnvLoader.LoadResult dotEnv = DotEnvLoader.loadDefault();
        Optional<LlmConfig> maybeConfig = LlmConfig.tryLoad(DEFAULT_MODEL);
        if (maybeConfig.isEmpty()) {
            out.println("[Error] 未检测到真实大模型 API Key，无法启动问答终端。");
            out.println("[Hint] 请复制 .env.example 为 .env 并配置 DEEPSEEK_API_KEY（或设置环境变量 LLM_API_KEY）。");
            return;
        }

        LlmConfig config = maybeConfig.get();
        try (AgentLogger logger = AgentLogger.createInCurrentDirectory()) {
            out.println("[Log] 运行日志文件: " + logger.logFile());
            String sourceNote = dotEnv.sourcePath() != null
                ? "配置来源: 环境变量 + " + dotEnv.sourcePath().toAbsolutePath()
                : "配置来源: 系统环境变量";
            out.printf("[LLM] 已接入真实模型 endpoint=%s, model=%s, stream=%s (%s)%n",
                config.chatCompletionsEndpoint(), config.model(), config.stream(), sourceNote);

            ToolRegistry registry = BuiltinTools.createDefaultRegistry();
            LlmClient llmClient = new OpenAiCompatibleLlmClient(config, logger);
            ReActAgent agent = new ReActAgent(llmClient, registry, AgentConfig.defaults(), logger);

            InteractiveChatConsole console = new InteractiveChatConsole(
                agent,
                System.in,
                out,
                consoleCharset,
                true,
                config.stream(),
                logger
            );
            console.start();
        }
    }

    /**
     * 解析交互终端字符集，默认统一使用 UTF-8；仅在显式配置 {@code -Dagent.console.charset} 时覆盖。
     */
    private static Charset resolveConsoleCharset() {
        String configured = System.getProperty(CONSOLE_CHARSET_PROPERTY);
        if (configured != null && !configured.isBlank()) {
            try {
                return Charset.forName(configured.trim());
            } catch (Exception ignored) {
                // 非法字符集名称回退至 UTF-8
            }
        }
        return StandardCharsets.UTF_8;
    }
}
