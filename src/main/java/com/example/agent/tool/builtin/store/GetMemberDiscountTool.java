package com.example.agent.tool.builtin.store;

import com.example.agent.tool.AbstractTool;
import com.example.agent.tool.AgentTool;
import com.example.agent.tool.ToolSupport;
import java.util.List;
import java.util.Map;

/**
 * 会员折扣查询工具：返回指定会员等级的折扣系数（原价乘以该系数即为折后价）。
 * <p>用于验证 Agent 将查询结果与数学工具组合的多步推理。</p>
 */
@AgentTool(
    name = "get_member_discount",
    description = "查询指定会员等级的折扣系数。普通会员 1.0（无折扣），VIP 0.9（9折），SVIP 0.8（8折）。返回折扣系数，乘以原价即为折后价。")
public final class GetMemberDiscountTool extends AbstractTool {

    private static final Map<String, Double> DISCOUNTS = Map.of(
        "普通", 1.0,
        "VIP", 0.9,
        "SVIP", 0.8);

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "member_level", Map.of("type", "string", "description", "会员等级：普通 / VIP / SVIP")),
            "required", List.of("member_level"));
    }

    @Override
    public String execute(Map<String, Object> arguments) {
        String level = ToolSupport.requireString(arguments, "member_level").trim();
        for (Map.Entry<String, Double> entry : DISCOUNTS.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(level)) {
                return ToolSupport.formatNumber(entry.getValue());
            }
        }
        return "[Error] Unknown member level: " + level + " (可用: " + String.join(", ", DISCOUNTS.keySet()) + ")";
    }
}
