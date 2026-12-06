package com.zhang.llmproxy.plugin;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * 测试工具：把夹具插件打包成真正的插件 jar，用于验证目录扫描与 ServiceLoader 发现
 */
final class PluginJarBuilder {

    private static final String SERVICE_FILE = "META-INF/services/com.zhang.llmproxy.plugin.api.LlmProxyPlugin";

    private PluginJarBuilder() {
    }

    /**
     * 生成包含指定插件类与 SPI 注册文件的 jar
     */
    static File build(File directory, String jarName, Class<?> pluginClass) throws IOException {
        File jar = new File(directory, jarName);
        String resource = pluginClass.getName().replace('.', '/') + ".class";
        byte[] classBytes = readAll(pluginClass.getClassLoader().getResourceAsStream(resource));
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar))) {
            out.putNextEntry(new JarEntry(SERVICE_FILE));
            out.write((pluginClass.getName() + "\n").getBytes("UTF-8"));
            out.closeEntry();
            out.putNextEntry(new JarEntry(resource));
            out.write(classBytes);
            out.closeEntry();
        }
        return jar;
    }

    /**
     * 生成一个损坏的插件 jar：注册文件指向不存在的类
     */
    static File buildBroken(File directory, String jarName) throws IOException {
        File jar = new File(directory, jarName);
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar))) {
            out.putNextEntry(new JarEntry(SERVICE_FILE));
            out.write("com.example.notsuch.BrokenPlugin\n".getBytes("UTF-8"));
            out.closeEntry();
        }
        return jar;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        while ((read = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        in.close();
        return buffer.toByteArray();
    }
}
