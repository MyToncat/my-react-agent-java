package com.example.agent.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记一个类为可供 Agent 调用的工具，并声明其全局唯一名称与功能描述。
 * <p>标注该注解且实现 {@link Tool} 的具体类，会被 {@link ToolScanner} 自动发现并注册，
 * 无需在注册中心手工登记。以后新增工具只需新建一个带本注解的类即可。</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface AgentTool {

    /**
     * 全局唯一工具名称（建议仅使用字母、数字和下划线）。
     */
    String name();

    /**
     * 工具功能描述，直接影响大模型在推理阶段是否选择该工具。
     */
    String description();
}
