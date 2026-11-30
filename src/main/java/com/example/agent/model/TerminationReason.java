package com.example.agent.model;

/**
 * ReAct 循环的终止原因，用于区分"正常收敛"与各类异常中断。
 */
public enum TerminationReason {
    /** 模型给出最终答案，正常收敛 */
    CONVERGED,
    /** 检测到模型连续重复调用相同工具（原地打转），判定为死循环 */
    LOOP_DETECTED,
    /** 达到最大步数预算仍未收敛（任务可能较复杂，或隐性死循环） */
    MAX_STEPS
}
