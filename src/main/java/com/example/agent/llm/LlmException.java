package com.example.agent.llm;

/**
 * 大模型调用异常，封装 HTTP 状态码、错误响应体或网络/解析故障信息。
 */
public class LlmException extends RuntimeException {
    /** HTTP 状态码；若异常发生在网络传输或 JSON 解析阶段则为 -1 */
    private final int statusCode;
    /** 服务端返回的原始错误响应体（若有） */
    private final String responseBody;

    /**
     * 构造仅包含错误描述的异常（无 HTTP 状态码）。
     */
    public LlmException(String message) {
        this(message, -1, null, null);
    }

    /**
     * 构造包装底层原因（如 I/O 或中断异常）的调用异常。
     */
    public LlmException(String message, Throwable cause) {
        this(message, -1, null, cause);
    }

    /**
     * 构造包含 HTTP 状态码与服务端错误响应体的异常。
     */
    public LlmException(String message, int statusCode, String responseBody) {
        this(message, statusCode, responseBody, null);
    }

    /**
     * 构造包含完整错误描述、HTTP 状态码、响应体与底层异常原因的调用异常。
     */
    public LlmException(String message, int statusCode, String responseBody, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.responseBody = responseBody;
    }

    /** 返回服务端返回的 HTTP 状态码；非 HTTP 错误场景返回 {@code -1} */
    public int getStatusCode() {
        return statusCode;
    }

    /** 返回服务端原始错误响应体（若有） */
    public String getResponseBody() {
        return responseBody;
    }
}
