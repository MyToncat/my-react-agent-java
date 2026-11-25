package com.example.agent.log;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * 线程安全的 ReAct Agent 文件日志记录器（零外部依赖）。
 * <p>职责：
 * <ul>
 *   <li>在当前工作目录下生成带时间戳的日志文件（如 {@code react-agent-20261125_150000.log}）；</li>
 *   <li>为每条日志统一加上毫秒级时间戳、级别与事件标签，记录完整输入与输出上下文；</li>
 *   <li>每次写入后立即 {@code flush}，确保异常退出或强制中断时日志不丢失。</li>
 * </ul>
 * </p>
 */
public final class AgentLogger implements AutoCloseable {
    /** 文件名时间戳格式（精确到秒，避免 Windows 文件名非法字符 ':'） */
    private static final DateTimeFormatter FILE_TS_FORMATTER =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    /** 日志行内时间戳格式（精确到毫秒） */
    private static final DateTimeFormatter LOG_TS_FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final Path logFile;
    private final BufferedWriter writer;
    private final Object lock = new Object();

    private AgentLogger(Path logFile, BufferedWriter writer) {
        this.logFile = logFile;
        this.writer = writer;
    }

    /**
     * 返回空操作日志器，供不需要落盘日志的场景或兼容旧构造函数使用。
     */
    public static AgentLogger noop() {
        return new AgentLogger(null, null);
    }

    /**
     * 在当前工作目录下创建带时间戳的日志文件，文件名为 {@code react-agent-yyyyMMdd_HHmmss.log}。
     */
    public static AgentLogger createInCurrentDirectory() {
        return createInDirectory(Path.of("."));
    }

    /**
     * 在指定目录下创建带时间戳的日志文件；若目录不存在会自动创建。
     *
     * @param directory 目标日志目录
     * @return 已打开写入通道的 {@link AgentLogger}
     */
    public static AgentLogger createInDirectory(Path directory) {
        Objects.requireNonNull(directory, "directory must not be null");
        try {
            Files.createDirectories(directory);
            String fileName = "react-agent-" + LocalDateTime.now().format(FILE_TS_FORMATTER) + ".log";
            Path target = directory.resolve(fileName).normalize().toAbsolutePath();
            BufferedWriter bw = Files.newBufferedWriter(
                target,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
            );
            return new AgentLogger(target, bw);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create log file in directory: " + directory, e);
        }
    }

    /**
     * 返回当前日志文件的绝对路径；若为空操作日志器则返回 {@code null}。
     */
    public Path logFile() {
        return logFile;
    }

    /**
     * 记录 INFO 级别日志。
     */
    public void info(String event, String message) {
        write("INFO", event, message);
    }

    /**
     * 记录 WARN 级别日志。
     */
    public void warn(String event, String message) {
        write("WARN", event, message);
    }

    /**
     * 记录 ERROR 级别日志。
     */
    public void error(String event, String message) {
        write("ERROR", event, message);
    }

    private void write(String level, String event, String message) {
        if (writer == null) {
            return;
        }
        String timestamp = LocalDateTime.now().format(LOG_TS_FORMATTER);
        String safeEvent = (event == null || event.isBlank()) ? "GENERAL" : event.trim();
        // 对多行内容做缩进处理，既保留 JSON/长文本可读性，又保证每条日志以时间戳开头
        String normalizedMsg = (message == null ? "" : message)
            .replace("\r\n", "\n")
            .replace("\n", "\n    ");

        String line = String.format("[%s] [%-5s] [%-18s] %s", timestamp, level, safeEvent, normalizedMsg);
        synchronized (lock) {
            try {
                writer.write(line);
                writer.newLine();
                writer.flush();
            } catch (IOException e) {
                // 日志写入失败不应反向中断主业务流程，输出到标准错误供排查
                System.err.println("[LoggerError] Failed to write log entry: " + e.getMessage());
            }
        }
    }

    @Override
    public void close() {
        if (writer == null) {
            return;
        }
        synchronized (lock) {
            try {
                writer.flush();
                writer.close();
            } catch (IOException ignored) {
                // 关闭阶段忽略次要 I/O 异常
            }
        }
    }
}
