package com.example.agent.tool;

/**
 * 工具基类：从 {@link AgentTool} 注解自动读取名称与描述，子类只需实现参数 Schema 与执行逻辑。
 */
public abstract class AbstractTool implements Tool {

    private final String name;
    private final String description;

    protected AbstractTool() {
        AgentTool meta = getClass().getAnnotation(AgentTool.class);
        if (meta == null) {
            throw new IllegalStateException(
                getClass().getName() + " must be annotated with @AgentTool");
        }
        this.name = meta.name();
        this.description = meta.description();
    }

    @Override
    public final String name() {
        return name;
    }

    @Override
    public final String description() {
        return description;
    }
}
