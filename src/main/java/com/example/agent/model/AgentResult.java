package com.example.agent.model;

import java.util.List;

/**
 * ReAct Agent 单次运行的最终结果与完整执行轨迹。
 *
 * @param finalAnswer 最终答复文本，或失败/熔断时的说明信息
 * @param stepsUsed   本次循环实际消耗的推理步数
 * @param reason      循环终止原因（正常收敛 / 检测到死循环 / 达到步数上限）
 * @param trace       从系统提示词到结束的完整消息快照，便于审计与调试
 */
public record AgentResult(
    String finalAnswer,
    int stepsUsed,
    TerminationReason reason,
    List<Message> trace
) {
    public AgentResult {
        // 保证轨迹列表不可变，防止调用方误修改内部历史
        trace = trace == null ? List.of() : List.copyOf(trace);
    }

    /**
     * 是否正常收敛得出最终答案。
     */
    public boolean success() {
        return reason == TerminationReason.CONVERGED;
    }
}
