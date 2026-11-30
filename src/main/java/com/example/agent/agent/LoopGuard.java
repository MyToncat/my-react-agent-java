package com.example.agent.agent;

import com.example.agent.model.ToolCall;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 原地打转检测器：记录最近若干次工具调用的"签名"（工具名 + 规范化参数），
 * 若连续多次完全相同则判定为死循环。
 * <p>用于区分"复杂任务需要多步推进"与"模型在相同调用上原地打转"。</p>
 */
public final class LoopGuard {

    private final int maxRepeat;
    private final Deque<String> recentSignatures = new ArrayDeque<>();

    /**
     * @param maxRepeat 连续重复多少次即判定为死循环（至少为 2）
     */
    public LoopGuard(int maxRepeat) {
        if (maxRepeat < 2) {
            throw new IllegalArgumentException("maxRepeat must be >= 2");
        }
        this.maxRepeat = maxRepeat;
    }

    /**
     * 记录一次工具调用并返回是否判定为死循环。
     * <p>仅当最近 {@code maxRepeat} 次调用的签名完全相同才返回 {@code true}。</p>
     */
    public boolean isStuck(ToolCall call) {
        String signature = signatureOf(call);
        recentSignatures.addLast(signature);
        if (recentSignatures.size() > maxRepeat) {
            recentSignatures.removeFirst();
        }
        if (recentSignatures.size() < maxRepeat) {
            return false;
        }
        return new HashSet<>(recentSignatures).size() == 1;
    }

    /** 生成与参数顺序无关的稳定签名，避免 Map 迭代顺序不同导致误判。 */
    private static String signatureOf(ToolCall call) {
        String name = call.name() == null ? "" : call.name();
        if (call.arguments() == null || call.arguments().isEmpty()) {
            return name + "()";
        }
        String args = call.arguments().entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining(","));
        return name + "(" + args + ")";
    }
}
