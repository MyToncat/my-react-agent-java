package com.example.agent.tool;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * 内置基础工具集工厂，提供四则运算与系统时间查询能力，便于快速构建可交互的 ReAct Agent。
 */
public final class BuiltinTools {

    private BuiltinTools() {
    }

    /**
     * 创建并注册全部内置工具到新的 {@link ToolRegistry} 实例。
     */
    public static ToolRegistry createDefaultRegistry() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(mathTool("add", "Calculate the sum of two numbers (a + b)", Double::sum));
        registry.register(mathTool("subtract", "Calculate the difference of two numbers (a - b)", (a, b) -> a - b));
        registry.register(mathTool("multiply", "Calculate the product of two numbers (a * b)", (a, b) -> a * b));
        registry.register(mathTool("divide", "Calculate the quotient of two numbers (a / b)", (a, b) -> {
            if (b == 0.0) {
                throw new IllegalArgumentException("Division by zero is not allowed");
            }
            return a / b;
        }));
        registry.register(currentTimeTool());
        return registry;
    }

    /**
     * 构造双目数值运算工具（统一定义入参 {@code a}、{@code b} 的 JSON Schema 并委托具体算子执行）。
     */
    private static Tool mathTool(String name, String description, DoubleBinaryOperator op) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return description;
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Map.of(
                    "type", "object",
                    "properties", Map.of(
                        "a", Map.of("type", "number", "description", "First operand"),
                        "b", Map.of("type", "number", "description", "Second operand")
                    ),
                    "required", List.of("a", "b")
                );
            }

            @Override
            public String execute(Map<String, Object> arguments) {
                double a = requireNumber(arguments, "a");
                double b = requireNumber(arguments, "b");
                return formatNumber(op.apply(a, b));
            }
        };
    }

    /**
     * 构造获取当前本地系统时间（ISO-8601 带时区偏移格式）的无参工具。
     */
    private static Tool currentTimeTool() {
        return new Tool() {
            @Override
            public String name() {
                return "get_current_time";
            }

            @Override
            public String description() {
                return "Get the current local system date and time in ISO-8601 format";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Map.of(
                    "type", "object",
                    "properties", Map.of()
                );
            }

            @Override
            public String execute(Map<String, Object> arguments) {
                return ZonedDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            }
        };
    }

    /**
     * 从工具入参中提取数值字段，同时兼容 JSON 数字类型与可解析的数字字符串。
     */
    private static double requireNumber(Map<String, Object> arguments, String key) {
        Object raw = arguments.get(key);
        if (raw instanceof Number number) {
            return number.doubleValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            return Double.parseDouble(text.trim());
        }
        throw new IllegalArgumentException("Missing or invalid numeric parameter: " + key);
    }

    /**
     * 格式化计算结果：若数值精确等价于整数则省略小数点后的 {@code .0}。
     */
    private static String formatNumber(double value) {
        if (value == Math.rint(value) && Math.abs(value) <= Long.MAX_VALUE) {
            return String.valueOf((long) value);
        }
        return String.valueOf(value);
    }

    /** 二元浮点运算函数式接口 */
    @FunctionalInterface
    private interface DoubleBinaryOperator {
        double apply(double a, double b);
    }
}
