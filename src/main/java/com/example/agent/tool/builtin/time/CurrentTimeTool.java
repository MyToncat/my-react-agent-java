package com.example.agent.tool.builtin.time;

import com.example.agent.tool.AbstractTool;
import com.example.agent.tool.AgentTool;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * 系统时间工具：获取当前本地系统日期与时间（ISO-8601 带时区偏移格式）。
 */
@AgentTool(name = "get_current_time", description = "Get the current local system date and time in ISO-8601 format")
public final class CurrentTimeTool extends AbstractTool {

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of());
    }

    @Override
    public String execute(Map<String, Object> arguments) {
        return ZonedDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}
