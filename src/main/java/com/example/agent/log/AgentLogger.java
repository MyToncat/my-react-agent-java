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
 * 线程安全的 ReAct Agent 文件日志记录器（默认 UTF-8 编码、追加写入模式）。
 * <p>职责：
 * <ul>
 *   <li>在当前工作目录（或指定目录）以追加模式写入 {@code react-agent.log}；</li>
 *   <li>为每条日志统一加上毫秒级时间戳、级别与事件标签，并针对单行/多行结构化内容做清晰排版；</li>
 *   <li>每次写入后立即 {@code flush}，确保异常退出或强制中断时日志不丢失。</li>
 * </ul>
 * </p>
 */
public final class AgentLogger implements AutoCloseable {
    /** 默认日志文件名（固定名称以便跨运行持续追加） */
    public static final String DEFAULT_LOG_FILE_NAME = "react-agent.log";

    /** 日志行内时间戳格式（精确到毫秒） */
    private static final DateTimeFormatter LOG_TS_FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /** 跨进程/跨次运行追加日志时的会话分隔线 */
    private static final String SESSION_DIVIDER =
        "--------------------------------------------------------------------------------";
    /** 单次运行内部不同对话轮次的分隔线 */
    private static final String TURN_DIVIDER =
        "================================================================================";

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
     * 在当前工作目录下以追加模式打开或创建默认日志文件 {@code react-agent.log}。
     */
    public static AgentLogger createInCurrentDirectory() {
        return createInDirectory(Path.of("."));
    }

    /**
     * 在指定目录下以追加模式打开或创建 {@code react-agent.log}；若目录不存在会自动创建。
     *
     * @param directory 目标日志目录
     * @return 已打开追加写入通道的 {@link AgentLogger}
     */
    public static AgentLogger createInDirectory(Path directory) {
        Objects.requireNonNull(directory, "directory must not be null");
        return create(directory.resolve(DEFAULT_LOG_FILE_NAME));
    }

    /**
     * 以 UTF-8 编码和追加模式打开或创建指定日志文件；若父目录不存在会自动创建。
     *
     * @param logFile 目标日志文件路径
     * @return 已打开追加写入通道的 {@link AgentLogger}
     */
    public static AgentLogger create(Path logFile) {
        Objects.requireNonNull(logFile, "logFile must not be null");
        try {
            Path target = logFile.normalize().toAbsolutePath();
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            boolean hasExistingContent = Files.isRegularFile(target) && Files.size(target) > 0;
            BufferedWriter bw = Files.newBufferedWriter(
                target,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
            );
            AgentLogger logger = new AgentLogger(target, bw);
            // 追加到已有非空日志文件时插入空行与会话分隔线，区分不同运行批次
            if (hasExistingContent) {
                logger.writeRawLine("");
                logger.writeRawLine(SESSION_DIVIDER);
            }
            return logger;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to open log file: " + logFile, e);
        }
    }

    /**
     * 返回当前日志文件的绝对路径；若为空操作日志器则返回 {@code null}。
     */
    public Path logFile() {
        return logFile;
    }

    /**
     * 写入一条对话轮次分隔线，便于在追加日志中快速定位每次提问的边界。
     */
    public void turnSeparator() {
        if (writer == null) {
            return;
        }
        writeRawLine(TURN_DIVIDER);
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

    /**
     * 格式化并线程安全地写入一条带时间戳、级别与事件标签的日志。
     * <p>单行消息直接跟在标签后；多行消息自动换行并统一缩进 2 个空格，末尾追加空行以提升可读性。</p>
     */
    private void write(String level, String event, String message) {
        if (writer == null) {
            return;
        }
        String timestamp = LocalDateTime.now().format(LOG_TS_FORMATTER);
        String safeEvent = (event == null || event.isBlank()) ? "GENERAL" : event.trim();
        String normalizedMsg = (message == null ? "" : message)
            .replace("\r\n", "\n")
            .stripTrailing();

        StringBuilder entry = new StringBuilder();
        entry.append(String.format("[%s] [%-5s] [%s]", timestamp, level, safeEvent));
        boolean multiLine = normalizedMsg.contains("\n");
        if (!normalizedMsg.isEmpty()) {
            if (!multiLine) {
                entry.append(' ').append(normalizedMsg);
            } else {
                String[] lines = normalizedMsg.split("\n", -1);
                for (String line : lines) {
                    entry.append('\n');
                    if (!line.isEmpty()) {
                        entry.append("  ").append(line);
                    }
                }
            }
        }

        synchronized (lock) {
            try {
                writer.write(entry.toString());
                writer.newLine();
                if (multiLine) {
                    writer.newLine();
                }
                writer.flush();
            } catch (IOException e) {
                // 日志写入失败不应反向中断主业务流程，输出到标准错误供排查
                System.err.println("[LoggerError] Failed to write log entry: " + e.getMessage());
            }
        }
    }

    /**
     * 线程安全地写入原始文本行（用于分隔线与空行）并立即刷盘。
     */
    private void writeRawLine(String text) {
        synchronized (lock) {
            try {
                writer.write(text);
                writer.newLine();
                writer.flush();
            } catch (IOException e) {
                System.err.println("[LoggerError] Failed to write log divider: " + e.getMessage());
            }
        }
    }

    /**
     * 刷盘并关闭底层日志写入流。
     */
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
