package com.example.agent.cli;

import com.example.agent.agent.AgentConfig;
import com.example.agent.agent.ReActAgent;
import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmException;
import com.example.agent.llm.LlmResponse;
import com.example.agent.llm.OfflineRuleLlmClient;
import com.example.agent.model.Message;
import com.example.agent.tool.BuiltinTools;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link InteractiveChatConsole} 自助交互问答闭环测试。
 * <p>验证动态输入问答、内置斜杠命令（/tools、/trace、/reset、/exit）、多轮上下文保留及异常隔离。</p>
 */
class InteractiveChatConsoleTest {

    @Test
    void testInteractiveSessionWithDynamicQueriesAndCommands() {
        ReActAgent agent = new ReActAgent(
            new OfflineRuleLlmClient(),
            BuiltinTools.createDefaultRegistry(),
            AgentConfig.defaults()
        );

        String simulatedUserInput = String.join("\n",
            "/help",
            "/tools",
            "125 * 8",
            "10 / 0",
            "现在几点了",
            "/trace",
            "/reset",
            "什么是量子计算？",
            "/exit"
        ) + "\n";

        ByteArrayInputStream in = new ByteArrayInputStream(simulatedUserInput.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);

        InteractiveChatConsole console = new InteractiveChatConsole(
            agent, in, out, StandardCharsets.UTF_8, true
        );
        console.start();

        String output = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Java ReAct Agent 自助问答终端"));
        assertTrue(output.contains("multiply"));
        assertTrue(output.contains("1000"));
        assertTrue(output.contains("Division by zero is not allowed"));
        assertTrue(output.contains("get_current_time"));
        assertTrue(output.contains("推理轨迹显示已关闭"));
        assertTrue(output.contains("已清空历史上下文"));
        assertTrue(output.contains("DEEPSEEK_API_KEY"));
        assertTrue(output.contains("再见！"));
    }

    @Test
    void testMultiTurnContextPreservedAndLlmErrorDoesNotCrashRepl() {
        // 模拟多轮对话：检查第 2 轮提问时，历史中仍保留第 1 轮问答；第 2 轮抛异常后第 3 轮仍可继续
        LlmClient statefulClient = (messages, tools) -> {
            String lastContent = messages.get(messages.size() - 1).content();
            if ("触发异常".equals(lastContent)) {
                throw new LlmException("模拟网络超时");
            }
            if ("我上一句问了什么".equals(lastContent)) {
                boolean sawFirstQuestion = messages.stream()
                    .anyMatch(m -> m.role() == Message.Role.USER && "你好".equals(m.content()));
                return new LlmResponse(sawFirstQuestion ? "你上一句问的是：你好" : "没有历史记忆", List.of());
            }
            return new LlmResponse("收到：" + lastContent, List.of());
        };

        ReActAgent agent = new ReActAgent(statefulClient, BuiltinTools.createDefaultRegistry(), AgentConfig.defaults());
        String input = "你好\n触发异常\n我上一句问了什么\n/reset\n我上一句问了什么\nquit\n";

        ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);

        new InteractiveChatConsole(agent, in, out, StandardCharsets.UTF_8, false).start();

        String output = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("收到：你好"));
        assertTrue(output.contains("[模型调用失败] 模拟网络超时"));
        assertTrue(output.contains("你上一句问的是：你好"));
        assertTrue(output.contains("没有历史记忆"));
        assertFalse(output.isEmpty());
    }
}
