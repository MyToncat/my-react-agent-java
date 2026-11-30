package com.example.agent.tool.builtin.math;

import com.example.agent.tool.AbstractTool;
import com.example.agent.tool.ToolSupport;
import java.util.List;
import java.util.Map;

/**
 * 双目数值运算工具的公共基类：统一参数 Schema（{@code a}、{@code b}）与执行流程，子类只需实现具体运算。
 */
public abstract class BinaryMathTool extends AbstractTool {

    @Override
    public final Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "a", Map.of("type", "number", "description", "First operand"),
                "b", Map.of("type", "number", "description", "Second operand")),
            "required", List.of("a", "b"));
    }

    @Override
    public final String execute(Map<String, Object> arguments) {
        double a = ToolSupport.requireNumber(arguments, "a");
        double b = ToolSupport.requireNumber(arguments, "b");
        return ToolSupport.formatNumber(apply(a, b));
    }

    /**
     * 具体的二元运算。
     */
    protected abstract double apply(double a, double b);
}
