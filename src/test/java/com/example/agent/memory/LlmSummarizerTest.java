package com.example.agent.memory;

import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmResponse;
import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.Tool;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LlmSummarizer} 滚动摘要提示词拼装与调用契约测试。
 */
class LlmSummarizerTest {

    @Test
    void sendsEmptyToolListAndMergesExistingSummaryWithEvictedTurns() {
        List<List<Message>> capturedPrompts = new ArrayList<>();
        List<Collection<Tool>> capturedTools = new ArrayList<>();

        LlmClient stubClient = (messages, tools) -> {
            capturedPrompts.add(messages);
            capturedTools.add(tools);
            return new LlmResponse("  目标：计算价格；结论：单价100元  ", List.of());
        };

        LlmSummarizer summarizer = new LlmSummarizer(stubClient);
        List<Message> evicted = List.of(
            Message.user("MacBook 多少钱"),
            Message.assistant("查一下", List.of(new ToolCall("c1", "get_product_price", Map.of("name", "MacBook")))),
            Message.toolResult("c1", "100"),
            Message.assistant("单价 100 元", List.of())
        );

        String summary = summarizer.summarize("旧摘要：用户偏好使用 Java 21", evicted);

        assertEquals("目标：计算价格；结论：单价100元", summary);
        assertEquals(1, capturedTools.size());
        assertTrue(capturedTools.get(0).isEmpty(), "摘要调用不应传递任何工具定义");

        String userPrompt = capturedPrompts.get(0).get(1).content();
        assertTrue(userPrompt.contains("已有历史摘要"));
        assertTrue(userPrompt.contains("用户偏好使用 Java 21"));
        assertTrue(userPrompt.contains("get_product_price"));
    }
}
