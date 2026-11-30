package com.example.agent.tool.builtin.math;

import com.example.agent.tool.AgentTool;

/**
 * 乘法工具：计算两个数的积（{@code a * b}）。
 */
@AgentTool(name = "multiply", description = "Calculate the product of two numbers (a * b)")
public final class MultiplyTool extends BinaryMathTool {

    @Override
    protected double apply(double a, double b) {
        return a * b;
    }
}
