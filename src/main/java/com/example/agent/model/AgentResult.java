package com.example.agent.model;

import java.util.List;

/**
 * ReAct Agent 单次运行的最终结果与完整执行轨迹。
 *
 * @param success     是否正常收敛得出最终答案；若触发最大步数熔断则为 false
 * @param finalAnswer 最终答复文本，或失败/熔断时的说明信息
 * @param stepsUsed   本次循环实际消耗的推理步数
 * @param trace       从系统提示词到结束的完整消息快照，便于审计与调试
 */
public record AgentResult(
    boolean success,
    String finalAnswer,
    int stepsUsed,
    List<Message> trace
) {
    public AgentResult {
        // 保证轨迹列表不可变，防止调用方误修改内部历史
        trace = trace == null ? List.of() : List.copyOf(trace);
    }
}
