package com.example.agent.tool;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 包扫描器：自动发现指定包下标注 {@link AgentTool} 且实现 {@link Tool} 的具体类并实例化。
 * <p>同时兼容开发期 {@code target/classes} 目录（{@code file} 协议）与运行期 Fat JAR（{@code jar} 协议）。</p>
 */
public final class ToolScanner {

    private static final String CLASS_SUFFIX = ".class";

    private ToolScanner() {
    }

    /**
     * 递归扫描指定包及其子包，返回所有可实例化的工具实例。
     *
     * @param basePackage 待扫描的包名（例如 {@code com.example.agent.tool.builtin}）
     */
    public static List<Tool> scan(String basePackage) {
        List<Tool> tools = new ArrayList<>();
        String path = basePackage.replace('.', '/');
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        try {
            Enumeration<URL> resources = classLoader.getResources(path);
            while (resources.hasMoreElements()) {
                collect(basePackage, resources.nextElement(), tools);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan package: " + basePackage, e);
        }
        return tools;
    }

    private static void collect(String basePackage, URL url, List<Tool> out) throws IOException {
        if ("file".equals(url.getProtocol())) {
            scanDirectory(basePackage, toFile(url), out);
        } else if ("jar".equals(url.getProtocol())) {
            scanJar(basePackage, url, out);
        }
    }

    private static File toFile(URL url) throws IOException {
        try {
            return new File(url.toURI());
        } catch (URISyntaxException e) {
            throw new IOException("Invalid file URL: " + url, e);
        }
    }

    private static void scanDirectory(String packageName, File dir, List<Tool> out) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                scanDirectory(packageName + "." + file.getName(), file, out);
            } else if (file.getName().endsWith(CLASS_SUFFIX)) {
                String simpleName = file.getName().substring(0, file.getName().length() - CLASS_SUFFIX.length());
                instantiate(packageName + "." + simpleName, out);
            }
        }
    }

    private static void scanJar(String basePackage, URL url, List<Tool> out) throws IOException {
        String prefix = basePackage.replace('.', '/') + "/";
        JarFile jar = ((JarURLConnection) url.openConnection()).getJarFile();
        Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            String name = entry.getName();
            if (name.startsWith(prefix) && name.endsWith(CLASS_SUFFIX) && !name.contains("$")) {
                String className = name.substring(0, name.length() - CLASS_SUFFIX.length()).replace('/', '.');
                instantiate(className, out);
            }
        }
    }

    private static void instantiate(String className, List<Tool> out) {
        try {
            Class<?> cls = Class.forName(className);
            if (Tool.class.isAssignableFrom(cls)
                    && cls.isAnnotationPresent(AgentTool.class)
                    && !cls.isInterface()
                    && !Modifier.isAbstract(cls.getModifiers())) {
                out.add((Tool) cls.getDeclaredConstructor().newInstance());
            }
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // 跳过无法实例化、非工具或非具体类的条目
        }
    }
}
