package com.example.agent.llm;

/**
 * 大模型调用异常，封装 HTTP 状态码、错误响应体或网络/解析故障信息。
 */
public class LlmException extends RuntimeException {
    /** HTTP 状态码；若异常发生在网络传输或 JSON 解析阶段则为 -1 */
    private final int statusCode;
    /** 服务端返回的原始错误响应体（若有） */
    private final String responseBody;

    public LlmException(String message) {
        this(message, -1, null, null);
    }

    public LlmException(String message, Throwable cause) {
        this(message, -1, null, cause);
    }

    public LlmException(String message, int statusCode, String responseBody) {
        this(message, statusCode, responseBody, null);
    }

    public LlmException(String message, int statusCode, String responseBody, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.responseBody = responseBody;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public String getResponseBody() {
        return responseBody;
    }
}
