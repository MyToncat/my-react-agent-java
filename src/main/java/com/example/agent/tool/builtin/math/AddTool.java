package com.example.agent.tool.builtin.math;

import com.example.agent.tool.AgentTool;

/**
 * 加法工具：计算两个数的和（{@code a + b}）。
 */
@AgentTool(name = "add", description = "Calculate the sum of two numbers (a + b)")
public final class AddTool extends BinaryMathTool {

    @Override
    protected double apply(double a, double b) {
        return a + b;
    }
}
