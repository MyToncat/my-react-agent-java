package com.example.agent.tool.builtin.math;

import com.example.agent.tool.AgentTool;

/**
 * 减法工具：计算两个数的差（{@code a - b}）。
 */
@AgentTool(name = "subtract", description = "Calculate the difference of two numbers (a - b)")
public final class SubtractTool extends BinaryMathTool {

    @Override
    protected double apply(double a, double b) {
        return a - b;
    }
}
