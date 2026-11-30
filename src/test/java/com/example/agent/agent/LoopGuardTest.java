package com.example.agent.agent;

import com.example.agent.model.ToolCall;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LoopGuard} 原地打转检测逻辑单元测试。
 */
class LoopGuardTest {

    @Test
    void detectsConsecutiveIdenticalCalls() {
        LoopGuard guard = new LoopGuard(3);
        ToolCall call = new ToolCall("call-1", "multiply", Map.<String, Object>of("a", 6, "b", 7));

        assertFalse(guard.isStuck(call));  // 第 1 次
        assertFalse(guard.isStuck(call));  // 第 2 次
        assertTrue(guard.isStuck(call));   // 第 3 次连续相同 → 判定卡死
    }

    @Test
    void differentArgumentsDoNotTrigger() {
        LoopGuard guard = new LoopGuard(3);
        assertFalse(guard.isStuck(new ToolCall("c1", "get_product_price", Map.<String, Object>of("product_name", "MacBook Pro"))));
        assertFalse(guard.isStuck(new ToolCall("c2", "get_product_price", Map.<String, Object>of("product_name", "AirPods"))));
        assertFalse(guard.isStuck(new ToolCall("c3", "get_product_price", Map.<String, Object>of("product_name", "iPad"))));
    }

    @Test
    void argumentOrderDoesNotMatter() {
        LoopGuard guard = new LoopGuard(3);
        assertFalse(guard.isStuck(new ToolCall("c1", "multiply", Map.<String, Object>of("a", 6, "b", 7))));
        assertFalse(guard.isStuck(new ToolCall("c2", "multiply", Map.<String, Object>of("b", 7, "a", 6))));
        assertTrue(guard.isStuck(new ToolCall("c3", "multiply", Map.<String, Object>of("a", 6, "b", 7))));
    }
}
