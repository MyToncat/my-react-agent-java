package com.example.agent.llm;

import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.Tool;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 离线轻量规则客户端（仅在未配置真实大模型 API Key 时作为兜底）。
 * <p>不预设固定问题或答案，而是根据用户实时输入动态匹配二元四则运算或时间查询并调度对应工具；
 * 对于开放域复杂问答，则引导用户配置 {@code .env} 以接入真实大模型（如 {@code deepseek-flash}）。</p>
 */
public class OfflineRuleLlmClient implements LlmClient {
    private static final Pattern ARITHMETIC_PATTERN =
        Pattern.compile("(-?\\d+(?:\\.\\d+)?)\\s*([+\\-*/])\\s*(-?\\d+(?:\\.\\d+)?)");

    @Override
    public LlmResponse chat(List<Message> messages, Collection<Tool> availableTools) {
        Message last = messages.get(messages.size() - 1);

        // 若上一条是工具观察结果，则将真实工具执行结果汇总为最终答复
        if (last.role() == Message.Role.TOOL) {
            return new LlmResponse("工具返回结果：" + last.content(), List.of());
        }

        String query = last.content() == null ? "" : last.content().trim();
        String lower = query.toLowerCase();

        // 1. 匹配系统时间/日期类查询
        if (lower.contains("时间") || lower.contains("几点") || lower.contains("日期")
            || lower.contains("time") || lower.contains("date")) {
            return new LlmResponse(
                "Thought: 用户询问当前时间，调用 get_current_time 工具查询系统时间。",
                List.of(new ToolCall("call_" + shortId(), "get_current_time", Map.of()))
            );
        }

        // 2. 动态匹配二元四则运算表达式并映射到对应数学工具
        Matcher matcher = ARITHMETIC_PATTERN.matcher(query);
        if (matcher.find()) {
            double a = Double.parseDouble(matcher.group(1));
            String op = matcher.group(2);
            double b = Double.parseDouble(matcher.group(3));
            String toolName = switch (op) {
                case "+" -> "add";
                case "-" -> "subtract";
                case "*" -> "multiply";
                case "/" -> "divide";
                default -> throw new IllegalStateException("Unsupported operator: " + op);
            };
            return new LlmResponse(
                String.format("Thought: 识别到表达式 %s %s %s，调用 %s 工具执行计算。",
                    matcher.group(1), op, matcher.group(3), toolName),
                List.of(new ToolCall("call_" + shortId(), toolName, Map.of("a", a, "b", b)))
            );
        }

        // 3. 开放域问题提示配置真实大模型
        return new LlmResponse(
            "当前处于离线兜底模式（未检测到 API Key），仅支持基础四则运算（如 `18 + 24`）与时间查询（如 `现在几点`）。"
                + "请在 .env 文件中配置 DEEPSEEK_API_KEY 与 DEEPSEEK_MODEL=deepseek-flash 后重启，即可进行任意开放域自由问答。",
            List.of()
        );
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
