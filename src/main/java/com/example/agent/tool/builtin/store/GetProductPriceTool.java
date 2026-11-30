package com.example.agent.tool.builtin.store;

import com.example.agent.tool.AbstractTool;
import com.example.agent.tool.AgentTool;
import com.example.agent.tool.ToolSupport;
import java.util.List;
import java.util.Map;

/**
 * 商品单价查询工具：返回指定商品的单价（元）。
 * <p>内置固定价格表，用于验证 Agent 的多工具调用（查价 → 计算 → 折扣 → 时间）场景。</p>
 */
@AgentTool(
    name = "get_product_price",
    description = "查询指定商品的单价。支持的商品：MacBook Pro(18999)、iPhone(6999)、AirPods(1299)、iPad(3599)。返回商品单价（元）。")
public final class GetProductPriceTool extends AbstractTool {

    private static final Map<String, Double> PRICES = Map.of(
        "MacBook Pro", 18999.0,
        "iPhone", 6999.0,
        "AirPods", 1299.0,
        "iPad", 3599.0);

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "product_name", Map.of("type", "string", "description", "商品名称，如 MacBook Pro / iPhone / AirPods / iPad")),
            "required", List.of("product_name"));
    }

    @Override
    public String execute(Map<String, Object> arguments) {
        String name = ToolSupport.requireString(arguments, "product_name").trim();
        for (Map.Entry<String, Double> entry : PRICES.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return ToolSupport.formatNumber(entry.getValue());
            }
        }
        return "[Error] Unknown product: " + name + " (可用: " + String.join(", ", PRICES.keySet()) + ")";
    }
}
