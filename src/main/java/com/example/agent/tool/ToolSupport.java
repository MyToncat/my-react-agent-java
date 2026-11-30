package com.example.agent.tool;

import java.util.Map;

/**
 * 工具实现复用的参数解析与结果格式化助手。
 */
public final class ToolSupport {

    private ToolSupport() {
    }

    /**
     * 从工具入参中提取数值字段，同时兼容 JSON 数字类型与可解析的数字字符串。
     */
    public static double requireNumber(Map<String, Object> arguments, String key) {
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
     * 从工具入参中提取字符串字段；缺失时抛出异常。
     */
    public static String requireString(Map<String, Object> arguments, String key) {
        Object raw = arguments.get(key);
        if (raw == null) {
            throw new IllegalArgumentException("Missing string parameter: " + key);
        }
        return String.valueOf(raw);
    }

    /**
     * 格式化计算结果：若数值精确等价于整数则省略小数点后的 {@code .0}。
     */
    public static String formatNumber(double value) {
        if (value == Math.rint(value) && Math.abs(value) <= Long.MAX_VALUE) {
            return String.valueOf((long) value);
        }
        return String.valueOf(value);
    }
}
