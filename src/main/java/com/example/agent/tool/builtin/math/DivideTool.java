package com.example.agent.tool.builtin.math;

import com.example.agent.tool.AgentTool;

/**
 * 除法工具：计算两个数的商（{@code a / b}），除数为零时抛出异常。
 */
@AgentTool(name = "divide", description = "Calculate the quotient of two numbers (a / b)")
public final class DivideTool extends BinaryMathTool {

    @Override
    protected double apply(double a, double b) {
        if (b == 0.0) {
            throw new IllegalArgumentException("Division by zero is not allowed");
        }
        return a / b;
    }
}
