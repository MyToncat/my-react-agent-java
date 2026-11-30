# react-agent-java

一个基于 **Java 21** 实现的轻量级 **ReAct (Reason + Act) Agent** 框架与交互式问答终端，无重型 AI 框架依赖，核心仅使用 JDK `HttpClient` 与 Jackson，方便深入理解大模型 Agent 的推理循环、Function Calling 协议、SSE 流式聚合以及底层 HTTP 请求/响应细节。

## 核心特性

- **ReAct 核心循环引擎**：完整实现 `Reason（模型推理） -> Act（工具执行） -> Observe（观察回填） -> Final Answer` 闭环，支持 `maxSteps` 最大步数护栏防止死循环。
- **OpenAI / DeepSeek 兼容客户端**：支持同步 JSON 与 SSE（`text/event-stream`）流式增量输出，兼容 `reasoning_content`（思考过程）与流式分片 `tool_calls` 聚合。
- **工具注册与异常隔离**：内置四则运算与系统时间工具，支持通过 `Tool` 接口扩展自定义工具；工具执行异常会被安全捕获并作为 Observation 回传给模型继续决策。
- **滑动窗口会话记忆**：保留首位 `SYSTEM` 指令并维持 `assistant(tool_calls) -> tool` 消息成对完整性，避免上下文裁剪破坏接口协议。
- **默认 UTF-8 与全链路原生日志**：终端与日志文件默认使用 `UTF-8` 编码，日志文件 `react-agent.log` 以**追加模式**记录 Agent 执行步骤、工具调用及格式化后的**原生 HTTP 请求与响应**（自动对 `Authorization` 密钥脱敏）。

## 环境要求

- **JDK**：21 及以上
- **Maven**：3.8 及以上
- **大模型 API Key**：DeepSeek 或任意兼容 OpenAI `/chat/completions` 接口的服务

## 快速开始

### 1. 配置环境变量

复制模板文件 `.env.example` 为 `.env` 并填入你的 API Key：

```bash
cp .env.example .env
```

`.env` 支持的主要配置项（配置优先级：**系统环境变量 > `.env` 文件 > 默认值**）：

| 配置项 | 说明 | 默认值 |
| --- | --- | --- |
| `DEEPSEEK_API_KEY` / `LLM_API_KEY` | API 鉴权密钥（必填） | 无 |
| `DEEPSEEK_MODEL` / `LLM_MODEL` | 目标模型名称 | `deepseek-flash` |
| `DEEPSEEK_BASE_URL` / `LLM_BASE_URL` | API 基础地址（兼容根地址、`/v1` 或完整端点） | `https://api.deepseek.com` |
| `LLM_TEMPERATURE` | 采样温度（0.0 ~ 2.0） | `0.2` |
| `LLM_TIMEOUT_SECONDS` | 单次 HTTP 请求超时秒数 | `60` |
| `LLM_STREAM` | 是否默认开启 SSE 流式输出 | `true` |

> 可通过 `-Dagent.env.file=/path/to/.env` 或环境变量 `AGENT_ENV_FILE` 指定自定义配置文件路径。

### 2. 编译与打包

```bash
mvn clean package
```

打包完成后会在 `target/` 目录生成包含全部依赖的可执行 Fat JAR：`target/react-agent-java-1.0.0.jar`。

### 3. 启动交互式终端

```bash
java -jar target/react-agent-java-1.0.0.jar
```

> 终端与日志默认使用 UTF-8 编码；如需临时覆盖控制台字符集，可传入 `-Dagent.console.charset=GBK`。

### 4. 运行单元测试

```bash
mvn test
```

## 交互终端命令

启动后可在终端直接输入问题进行多轮对话，支持以下斜杠命令：

| 命令 | 说明 |
| --- | --- |
| `/help` | 查看可用命令帮助 |
| `/tools` | 查看当前已注册的工具列表 |
| `/trace` | 开启/关闭控制台思考过程与工具调用轨迹显示 |
| `/stream` | 切换流式输出（SSE）与同步输出模式 |
| `/reset` | 清空当前多轮对话记忆，开启新会话 |
| `/exit` | 退出问答终端（也支持 `/quit`、`exit`、`quit`） |

## 日志与调试

程序运行期间会在当前工作目录下以 **UTF-8 编码**和**追加模式**写入 `react-agent.log`，帮助清晰追踪 Agent 执行全过程与底层网络交互：

- `[USER_INPUT]`：用户输入内容（每轮以分隔线区分）
- `[AGENT_STEP]`：当前 ReAct 步数、阶段（`REASON`）、模式（`stream` / `sync`）、上下文消息数与可用工具数
- `[LLM_REQUEST]`：LLM 调用输入——模型名、是否流式、完整上下文消息（角色 + 内容 + 工具调用）及可用工具清单
- `[LLM_RESPONSE]`：LLM 调用输出——模型返回的思考/正文内容与工具调用请求
- `[LLM_STREAM]`：流式模式下收到的原生 SSE 数据流（逐条 `data:` 增量）
- `[TOOL_CALL]`：工具名称、调用 ID、入参、Observation 返回结果及耗时
- `[AGENT_OUTPUT]`：本轮执行状态、总步数、总耗时与最终答复

## 项目结构

```text
src/main/java/com/example/agent
├── Main.java                          # 启动入口（加载配置、初始化 UTF-8 终端与追加日志）
├── agent
│   ├── AgentConfig.java               # Agent 最大步数、记忆窗口与系统提示词配置
│   ├── AgentStreamListener.java       # Agent 流式事件监听接口（思考/正文/工具开始与结果）
│   └── ReActAgent.java                # ReAct 核心循环引擎
├── cli
│   └── InteractiveChatConsole.java    # 命令行交互式 REPL 控制台
├── config
│   └── DotEnvLoader.java              # 零依赖 .env 配置文件加载器
├── llm
│   ├── LlmClient.java                 # 大模型客户端抽象接口
│   ├── LlmConfig.java                 # 模型与 HTTP 客户端配置
│   ├── LlmException.java              # 模型调用异常封装
│   ├── LlmResponse.java               # 单步推理结果模型
│   ├── LlmStreamListener.java         # LLM 流式增量监听器
│   └── OpenAiCompatibleLlmClient.java # OpenAI / DeepSeek 兼容 HTTP + SSE 客户端
├── log
│   └── AgentLogger.java               # 线程安全 UTF-8 追加文件日志器
├── memory
│   └── Memory.java                    # 滑动窗口上下文记忆管理
├── model
│   ├── AgentResult.java               # 单轮运行最终结果与执行轨迹
│   ├── Message.java                   # 对话消息模型（SYSTEM/USER/ASSISTANT/TOOL）
│   └── ToolCall.java                  # 工具调用请求模型
└── tool
    ├── AgentTool.java                 # @AgentTool 工具注解（声明名称与描述）
    ├── AbstractTool.java              # 工具基类（自动从注解读取名称/描述）
    ├── Tool.java                      # 自定义工具接口契约
    ├── ToolRegistry.java              # 工具注册中心与异常隔离执行器
    ├── ToolScanner.java               # 包扫描器（自动发现 @AgentTool 工具）
    ├── ToolSupport.java               # 工具参数解析与结果格式化助手
    └── builtin
        ├── math                       # 内置四则运算工具（add/subtract/multiply/divide）
        │   ├── BinaryMathTool.java
        │   ├── AddTool.java
        │   ├── SubtractTool.java
        │   ├── MultiplyTool.java
        │   └── DivideTool.java
        ├── store                      # 内置商品价格/会员折扣工具（用于多工具调用验证）
        │   ├── GetProductPriceTool.java
        │   └── GetMemberDiscountTool.java
        └── time
            └── CurrentTimeTool.java   # 内置系统时间工具
```

## 自定义工具扩展

实现 `Tool` 接口（或继承 `AbstractTool`）并标注 `@AgentTool` 注解，放到 `com.example.agent.tool.builtin`（或任意被扫描的包）下即可**自动注册**，无需手工登记：

```java
@AgentTool(name = "echo", description = "Echo back the input text")
public final class EchoTool extends AbstractTool {

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "text", Map.of("type", "string", "description", "Text to echo")),
            "required", List.of("text"));
    }

    @Override
    public String execute(Map<String, Object> arguments) {
        return ToolSupport.requireString(arguments, "text");
    }
}
```

> 若需注册到自定义包，可在装配处调用 `ToolRegistry.scan("你的包名")`；个别工具也可通过 `registry.register(tool)` 手动注册。
