package com.example.agent;

import com.example.agent.agent.AgentConfig;
import com.example.agent.agent.ReActAgent;
import com.example.agent.cli.InteractiveChatConsole;
import com.example.agent.config.DotEnvLoader;
import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmConfig;
import com.example.agent.llm.OfflineRuleLlmClient;
import com.example.agent.llm.OpenAiCompatibleLlmClient;
import com.example.agent.log.AgentLogger;
import com.example.agent.model.AgentResult;
import com.example.agent.tool.BuiltinTools;
import com.example.agent.tool.ToolRegistry;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Java ReAct Agent 启动入口。
 * <p>支持两种运行方式：
 * <ul>
 *   <li>无命令行参数：启动交互式自助问答终端（REPL），由用户自由输入任意问题并支持多轮上下文；</li>
 *   <li>传入命令行参数：将参数作为单次问题直接执行并输出结果，便于脚本自动化集成。</li>
 * </ul>
 * 运行期间会在当前工作目录下自动生成带时间戳的日志文件（{@code react-agent-yyyyMMdd_HHmmss.log}），
 * 完整记录用户输入、模型请求/响应、工具调用与最终输出。</p>
 */
public class Main {
    private static final String DEFAULT_MODEL = "deepseek-flash";

    public static void main(String[] args) {
        Charset consoleCharset = resolveConsoleCharset();
        PrintStream out = new PrintStream(System.out, true, consoleCharset);

        try (AgentLogger logger = AgentLogger.createInCurrentDirectory()) {
            out.println("[Log] 运行日志文件: " + logger.logFile());
            AgentConfig agentConfig = AgentConfig.defaults();
            logger.info(
                "SESSION_START",
                "maxSteps=" + agentConfig.maxSteps() + " | maxMemoryMessages=" + agentConfig.maxMemoryMessages()
            );

            ToolRegistry registry = BuiltinTools.createDefaultRegistry();
            LlmClient llmClient = resolveLlmClient(out, logger);
            ReActAgent agent = new ReActAgent(llmClient, registry, agentConfig, logger);

            // 若命令行显式传入问题参数，则执行单轮问答后退出；否则进入自助交互终端
            if (args != null && args.length > 0) {
                String query = String.join(" ", args).trim();
                if (!query.isEmpty()) {
                    logger.info("USER_INPUT", query);
                    AgentResult result = agent.run(query);
                    String output = String.format("Agent (%d步) > %s", result.stepsUsed(), result.finalAnswer());
                    out.println(output);
                    logger.info("AGENT_OUTPUT", "success=" + result.success() + " | " + output);
                    logger.info("SESSION_END", "mode=single-shot");
                    return;
                }
            }

            InteractiveChatConsole console = new InteractiveChatConsole(
                agent,
                System.in,
                out,
                consoleCharset,
                true,
                logger
            );
            console.start();
            logger.info("SESSION_END", "mode=interactive");
        }
    }

    /**
     * 优先从系统环境变量与 {@code .env} 文件加载真实模型配置；未配置密钥时回退至离线规则客户端。
     */
    private static LlmClient resolveLlmClient(PrintStream out, AgentLogger logger) {
        DotEnvLoader.LoadResult dotEnv = DotEnvLoader.loadDefault();
        Optional<LlmConfig> maybeConfig = LlmConfig.tryLoad(DEFAULT_MODEL);
        if (maybeConfig.isPresent()) {
            LlmConfig config = maybeConfig.get();
            String sourceNote = dotEnv.sourcePath() != null
                ? "配置来源: 环境变量 + " + dotEnv.sourcePath().toAbsolutePath()
                : "配置来源: 系统环境变量";
            String info = String.format("[LLM] 已接入真实模型 endpoint=%s, model=%s (%s)",
                config.chatCompletionsEndpoint(), config.model(), sourceNote);
            out.println(info);
            logger.info("LLM_CONFIG", info);
            return new OpenAiCompatibleLlmClient(config, logger);
        }

        out.println("[Info] 未在 .env 文件或环境变量中检测到 DEEPSEEK_API_KEY / LLM_API_KEY，当前启用离线轻量规则模式。");
        out.println("[Info] 可复制 .env.example 为 .env 并填入 API Key（默认 deepseek-flash），重启即可接入真实大模型自由问答。");
        logger.warn("LLM_CONFIG", "No API key configured, falling back to OfflineRuleLlmClient");
        return new OfflineRuleLlmClient();
    }

    /**
     * 探测交互终端实际字符集（优先使用 System.console() 编码，避免 Windows 中文终端乱码）。
     */
    private static Charset resolveConsoleCharset() {
        if (System.console() != null) {
            return System.console().charset();
        }
//        String nativeEncoding = System.getProperty("native.encoding");
//        if (nativeEncoding != null && !nativeEncoding.isBlank()) {
//            try {
//                return Charset.forName(nativeEncoding);
//            } catch (Exception ignored) {
//                // 回退至 UTF-8
//            }
//        }
        return StandardCharsets.UTF_8;
    }
}
