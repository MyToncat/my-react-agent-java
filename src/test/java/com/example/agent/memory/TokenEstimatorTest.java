package com.example.agent.memory;

import com.example.agent.model.Message;
import com.example.agent.model.ToolCall;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TokenEstimator} 默认启发式 Token 估算逻辑测试。
 */
class TokenEstimatorTest {

    @Test
    void estimatesEmptyAndNullSafely() {
        TokenEstimator estimator = TokenEstimator.defaultHeuristic();
        assertEquals(0, TokenEstimator.estimateText(null));
        assertEquals(0, TokenEstimator.estimateText(""));
        assertEquals(0, estimator.estimate((Message) null));
        assertEquals(0, estimator.estimate(List.of()));
    }

    @Test
    void weightsCjkHigherThanAsciiAndIncludesToolCalls() {
        int asciiTokens = TokenEstimator.estimateText("Hello world!");
        int cjkTokens = TokenEstimator.estimateText("你好世界你好世界你好世界");
        assertTrue(cjkTokens > asciiTokens, "相同字符数下中文估算 Token 应高于纯英文");

        TokenEstimator estimator = TokenEstimator.defaultHeuristic();
        Message plain = Message.assistant("思考一下", List.of());
        Message withTool = Message.assistant(
            "思考一下",
            List.of(new ToolCall("call-1", "get_product_price", Map.of("product_name", "MacBook Pro")))
        );
        assertTrue(estimator.estimate(withTool) > estimator.estimate(plain));
    }
}
