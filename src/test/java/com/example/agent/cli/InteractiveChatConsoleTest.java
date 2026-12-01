package com.example.agent.cli;

import com.example.agent.agent.AgentConfig;
import com.example.agent.agent.ReActAgent;
import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmException;
import com.example.agent.llm.LlmResponse;
import com.example.agent.llm.LlmStreamListener;
import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.ToolRegistry;
import com.example.agent.tool.Tool;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link InteractiveChatConsole} 自助交互问答闭环测试（覆盖流式输出、工具调用与命令控制）。
 */
class InteractiveChatConsoleTest {

    /** 验证交互式会话在流式/同步切换、斜杠命令与工具异常恢复场景下的完整输出 */
    @Test
    void testInteractiveSessionWithStreamingAndCommands() {
        // 仅在测试内部构造轻量测试桩，生产代码已移除本地模拟大模型
        LlmClient testStub = new LlmClient() {
            @Override
            public LlmResponse chat(List<Message> messages, Collection<Tool> availableTools) {
                Message last = messages.get(messages.size() - 1);
                if (last.role() == Message.Role.TOOL) {
                    return new LlmResponse("结果：" + last.content(), List.of());
                }
                String query = last.content();
                if ("125 * 8".equals(query)) {
                    return new LlmResponse(
                        "先计算 125 * 8",
                        List.of(new ToolCall("c1", "multiply", Map.of("a", 125, "b", 8)))
                    );
                }
                if ("10 / 0".equals(query)) {
                    return new LlmResponse(
                        "尝试除法",
                        List.of(new ToolCall("c2", "divide", Map.of("a", 10, "b", 0)))
                    );
                }
                if ("现在几点了".equals(query)) {
                    return new LlmResponse(
                        "查询当前时间",
                        List.of(new ToolCall("c3", "get_current_time", Map.of()))
                    );
                }
                if ("10 + 20".equals(query)) {
                    return new LlmResponse(
                        "计算加法",
                        List.of(new ToolCall("c4", "add", Map.of("a", 10, "b", 20)))
                    );
                }
                return new LlmResponse("收到：" + query, List.of());
            }

            @Override
            public LlmResponse chatStream(
                List<Message> messages,
                Collection<Tool> availableTools,
                LlmStreamListener streamListener
            ) {
                LlmResponse resp = chat(messages, availableTools);
                if (resp.hasToolCalls()) {
                    streamListener.onReasoningToken(resp.thoughtOrAnswer());
                } else {
                    streamListener.onContentToken(resp.thoughtOrAnswer());
                }
                return resp;
            }
        };

        ReActAgent agent = new ReActAgent(
            testStub,
            ToolRegistry.scan("com.example.agent.tool.builtin"),
            AgentConfig.defaults()
        );

        String simulatedUserInput = String.join("\n",
            "/help",
            "/tools",
            "/memory",
            "125 * 8",
            "10 / 0",
            "现在几点了",
            "/stream",
            "10 + 20",
            "/trace",
            "/reset",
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
        assertTrue(output.contains("当前上下文记忆状态"));
        assertTrue(output.contains("[思考]"));
        assertTrue(output.contains("[工具#1] 调用 multiply"));
        assertTrue(output.contains("1000"));
        assertTrue(output.contains("Division by zero is not allowed"));
        assertTrue(output.contains("get_current_time"));
        assertTrue(output.contains("流式输出已关闭"));
        assertTrue(output.contains("Agent (2步) > 结果：30"));
        assertTrue(output.contains("推理轨迹显示已关闭"));
        assertTrue(output.contains("已清空历史上下文"));
        assertTrue(output.contains("再见！"));
    }

    /** 验证多轮上下文保留、/reset 清空记忆以及 LlmException 不中断 REPL 循环 */
    @Test
    void testMultiTurnContextPreservedAndLlmErrorDoesNotCrashRepl() {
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

        ReActAgent agent = new ReActAgent(statefulClient, ToolRegistry.scan("com.example.agent.tool.builtin"), AgentConfig.defaults());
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
