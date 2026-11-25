package com.example.agent.tool;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具注册中心与安全调度器。
 * <p>负责维护可用工具集合，并在调用时提供异常隔离，防止单个工具报错导致整个 Agent 循环崩溃。</p>
 */
public class ToolRegistry {
    // 使用并发 Map 支持运行期安全查询与注册
    private final Map<String, Tool> tools = new ConcurrentHashMap<>();

    /**
     * 注册一个工具实例；同名工具会被覆盖。
     */
    public void register(Tool tool) {
        if (tool == null || tool.name() == null || tool.name().isBlank()) {
            throw new IllegalArgumentException("Tool and tool name must not be blank");
        }
        tools.put(tool.name(), tool);
    }

    /**
     * 返回当前所有已注册工具的只读视图，用于组装 LLM 请求中的工具列表。
     */
    public Collection<Tool> allTools() {
        return Collections.unmodifiableCollection(tools.values());
    }

    /**
     * 安全执行指定工具。
     * <p>设计原则：工具不存在或执行异常时不向外抛错中断循环，而是格式化为 {@code [Error]} 文本，
     * 作为 Observation 回传给大模型，使其有机会在下一轮推理中修正参数或切换策略。</p>
     *
     * @param name 工具名称
     * @param args 调用参数
     * @return 工具执行结果或错误提示文本
     */
    public String executeSafely(String name, Map<String, Object> args) {
        Tool tool = tools.get(name);
        if (tool == null) {
            return "[Error] Unknown tool: " + name;
        }
        try {
            String result = tool.execute(args == null ? Map.of() : args);
            return result == null ? "" : result;
        } catch (Exception e) {
            return "[Error] Tool '" + name + "' execution failed: " + e.getMessage();
        }
    }
}
