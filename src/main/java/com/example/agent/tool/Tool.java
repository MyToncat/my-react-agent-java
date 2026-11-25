package com.example.agent.tool;

import java.util.Map;

/**
 * 可供 ReAct Agent 调用的工具统一契约。
 * <p>每个工具需自描述名称、用途及参数 JSON Schema，以便模型准确生成调用参数。</p>
 */
public interface Tool {

    /**
     * 返回全局唯一的工具名称（建议仅使用字母、数字和下划线）。
     */
    String name();

    /**
     * 返回工具功能描述，直接影响大模型在推理阶段是否选择该工具。
     */
    String description();

    /**
     * 返回符合 JSON Schema 规范的参数结构定义，供大模型理解入参类型与必填项。
     */
    Map<String, Object> parametersSchema();

    /**
     * 执行具体业务逻辑并返回文本化的观察结果（Observation）。
     * 允许直接抛出受检或非受检异常，将由 {@link ToolRegistry} 统一捕获并转换为错误观察信息。
     *
     * @param arguments 模型传入的结构化参数
     * @return 工具执行结果的文本表示
     * @throws Exception 执行失败时抛出异常
     */
    String execute(Map<String, Object> arguments) throws Exception;
}
