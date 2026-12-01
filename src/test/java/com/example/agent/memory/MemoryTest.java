package com.example.agent.memory;

import com.example.agent.agent.AgentConfig;
import com.example.agent.agent.ReActAgent;
import com.example.agent.llm.LlmClient;
import com.example.agent.llm.LlmResponse;
import com.example.agent.log.AgentLogger;
import com.example.agent.model.AgentResult;
import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import com.example.agent.tool.Tool;
import com.example.agent.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Memory} 分层上下文管理单元测试：
 * 覆盖旧版条数兼容裁剪、超长工具输出截断、Token 预算滑动窗口、按完整回合滚动摘要压缩以及异常降级兜底。
 */
class MemoryTest {

    @Test
    void legacyMaxMessagesConstructorPreservesSystemAndCleansOrphanToolMessages() {
        Memory memory = new Memory("SYS", 4);
        memory.add(Message.user("u1"));
        memory.add(Message.assistant("call", List.of(new ToolCall("c1", "add", Map.of()))));
        memory.add(Message.toolResult("c1", "3"));
        // 此时共 4 条：[SYS, u1, assistant(call), tool(c1)]
        // 再加 u2 后超出 maxMessages=4：先淘汰 u1，仍为 4 条；再加 a2 后淘汰 assistant(call)，必须连带清除孤立的 tool(c1)
        memory.add(Message.user("u2"));
        memory.add(Message.assistant("ok", List.of()));

        List<Message> snapshot = memory.snapshot();
        assertEquals(Message.Role.SYSTEM, snapshot.get(0).role());
        assertFalse(
            snapshot.stream().anyMatch(m -> m.role() == Message.Role.TOOL),
            "被淘汰的 ASSISTANT 对应的 TOOL 观察结果不能孤立残留"
        );
        assertEquals(List.of("SYS", "u2", "ok"), snapshot.stream().map(Message::content).toList());
    }

    @Test
    void truncatesOversizedToolOutputPreservingHeadAndTail() {
        MemoryConfig config = MemoryConfig.slidingWindowOnly(20, 4000, 120);
        Memory memory = new Memory("SYS", config);

        String longContent = "HEAD_MARKER_" + "x".repeat(500) + "_TAIL_MARKER";
        memory.add(Message.user("read log"));
        memory.add(Message.assistant("", List.of(new ToolCall("c1", "read_log", Map.of()))));
        memory.add(Message.toolResult("c1", longContent));

        Message storedTool = memory.snapshot().get(3);
        assertTrue(storedTool.content().length() <= 120, "截断后长度应不超过 maxToolOutputChars");
        assertTrue(storedTool.content().startsWith("HEAD_MARKER_"), "应保留工具输出头部内容");
        assertTrue(storedTool.content().endsWith("_TAIL_MARKER"), "应保留工具输出尾部内容");
        assertTrue(storedTool.content().contains("已截断中间"), "应显式标注截断提示");
    }

    @Test
    void slidingWindowEnforcesTokenBudgetEvenWithinMaxMessages() {
        // maxMessages 很大（20），但 maxTokens=150 很小，验证按 Token 预算触发滑动窗口裁剪
        MemoryConfig config = MemoryConfig.slidingWindowOnly(20, 150, 2000);
        Memory memory = new Memory("SYS", config);

        memory.add(Message.user("第一轮提问：" + "甲".repeat(30)));
        memory.add(Message.assistant("第一轮回答：" + "乙".repeat(30), List.of()));
        memory.add(Message.user("第二轮提问：" + "丙".repeat(30)));
        memory.add(Message.assistant("第二轮回答：" + "丁".repeat(30), List.of()));

        List<Message> snapshot = memory.snapshot();
        assertTrue(memory.estimateTokens() <= 150, "裁剪后估算 Token 应回落至上限以内");
        assertEquals("SYS", snapshot.get(0).content());
        assertTrue(
            snapshot.stream().noneMatch(m -> m.content().startsWith("第一轮提问")),
            "较早的对话应被 Token 滑动窗口淘汰"
        );
        assertTrue(
            snapshot.stream().anyMatch(m -> m.content().startsWith("第二轮回答")),
            "最新对话应保留"
        );
    }

    @Test
    void summarizesCompleteOlderTurnsAndUpdatesSummaryInPlace() {
        List<List<Message>> evictedBatches = new ArrayList<>();
        List<String> previousSummaries = new ArrayList<>();

        Summarizer recordingSummarizer = (existingSummary, evictedMessages) -> {
            previousSummaries.add(existingSummary);
            evictedBatches.add(evictedMessages);
            int turnCount = existingSummary == null ? 1 : 2;
            return "压缩版本#" + turnCount + "（最近吞并 " + evictedMessages.size() + " 条）";
        };

        // 触发水位 120 Token，硬上限 500 Token，保留最近 1 个完整回合
        MemoryConfig config = new MemoryConfig(30, 500, 120, 1, 2000);
        Memory memory = new Memory("SYS_PROMPT", config, recordingSummarizer, TokenEstimator.defaultHeuristic(), AgentLogger.noop());

        // Turn 1（包含完整的 tool call 链）
        memory.add(Message.user("查一下商品 A 的价格" + "。".repeat(20)));
        memory.add(Message.assistant("调用工具", List.of(new ToolCall("c1", "price", Map.of()))));
        memory.add(Message.toolResult("c1", "100元"));
        memory.add(Message.assistant("商品 A 价格是 100 元" + "。".repeat(20), List.of()));

        // Turn 2：添加后总 Token 超过 120，应触发第 1 次压缩：将完整的 Turn 1（4条）压成摘要，完整保留 Turn 2
        memory.add(Message.user("再查一下折扣" + "。".repeat(20)));
        memory.add(Message.assistant("好的，折扣是 9 折" + "。".repeat(20), List.of()));

        assertTrue(memory.hasSummary());
        assertEquals(1, evictedBatches.size());
        assertEquals(4, evictedBatches.get(0).size(), "应按完整 USER 回合切分并整体淘汰 Turn 1 的 4 条消息");
        assertEquals(null, previousSummaries.get(0));

        List<Message> afterFirst = memory.snapshot();
        assertEquals("SYS_PROMPT", afterFirst.get(0).content());
        assertTrue(afterFirst.get(1).role() == Message.Role.SYSTEM && afterFirst.get(1).content().startsWith(Memory.SUMMARY_PREFIX));
        assertTrue(afterFirst.get(2).content().startsWith("再查一下折扣"));

        // Turn 3：继续对话触发第 2 次滚动压缩，传入上一次摘要并原地更新唯一摘要槽位
        memory.add(Message.user("最后帮我下单吧" + "。".repeat(30)));
        assertEquals(2, evictedBatches.size());
        assertTrue(previousSummaries.get(1).contains("压缩版本#1"), "第二次压缩应接收第一次的旧摘要");

        long summaryMsgCount = memory.snapshot().stream()
            .filter(m -> m.role() == Message.Role.SYSTEM && m.content().startsWith(Memory.SUMMARY_PREFIX))
            .count();
        assertEquals(1L, summaryMsgCount, "滚动摘要应在主 SYSTEM 后原地更新，绝不产生多条摘要消息");
        assertTrue(memory.currentSummary().contains("压缩版本#2"));
    }

    @Test
    void fallsBackToSlidingWindowWhenSummarizerThrows() {
        Summarizer brokenSummarizer = (existing, evicted) -> {
            throw new RuntimeException("模拟摘要接口超时");
        };
        MemoryConfig config = new MemoryConfig(4, 500, 60, 1, 2000);
        Memory memory = new Memory("SYS", config, brokenSummarizer, TokenEstimator.defaultHeuristic(), AgentLogger.noop());

        memory.add(Message.user("第1轮用户长消息：" + "测".repeat(30)));
        memory.add(Message.assistant("第1轮助手长回复：" + "试".repeat(30), List.of()));
        memory.add(Message.user("第2轮用户消息"));
        memory.add(Message.assistant("第2轮助手消息", List.of()));

        assertFalse(memory.hasSummary(), "摘要器异常时不崩溃且不插入摘要");
        assertTrue(memory.snapshot().size() <= 4, "应降级为滑动窗口保证 maxMessages 硬上限");
        assertEquals("SYS", memory.snapshot().get(0).content());
    }

    @Test
    void integratesWithReActAgentMultiTurnAndToolTruncation() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool() {
            @Override
            public String name() {
                return "dump_report";
            }

            @Override
            public String description() {
                return "返回超长报告";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "REPORT_START_" + "A".repeat(800) + "_REPORT_END";
            }
        });

        AtomicInteger summarizeCalls = new AtomicInteger();
        LlmClient stubClient = (messages, tools) -> {
            // 识别摘要专用请求（tools 为空且系统提示词属于摘要助手）
            if (tools.isEmpty() && !messages.isEmpty() && messages.get(0).content().contains("摘要助手")) {
                summarizeCalls.incrementAndGet();
                return new LlmResponse("用户已获取过超长报告，报告结论正常。", List.of());
            }
            Message last = messages.get(messages.size() - 1);
            if (last.role() == Message.Role.TOOL) {
                assertTrue(last.content().length() <= 160, "送入模型的工具观察结果应已被截断");
                return new LlmResponse("已阅读报告：" + "好".repeat(30), List.of());
            }
            if (last.content().contains("生成报告")) {
                return new LlmResponse("调用报告工具", List.of(new ToolCall("t1", "dump_report", Map.of())));
            }
            return new LlmResponse("第二轮收尾：" + "行".repeat(30), List.of());
        };

        MemoryConfig memoryConfig = new MemoryConfig(20, 600, 120, 1, 160);
        AgentConfig agentConfig = new AgentConfig(5, "你是助手", memoryConfig);
        ReActAgent agent = new ReActAgent(stubClient, registry, agentConfig);

        Memory session = agent.newMemory();
        AgentResult r1 = agent.run("请生成报告并分析" + "！".repeat(20), session);
        assertTrue(r1.success());

        AgentResult r2 = agent.run("总结一下刚才的结论" + "！".repeat(20), session);
        assertTrue(r2.success());
        assertTrue(summarizeCalls.get() >= 1, "多轮超过阈值后应自动触发 LlmSummarizer 压缩");
        assertTrue(session.hasSummary());
    }
}
