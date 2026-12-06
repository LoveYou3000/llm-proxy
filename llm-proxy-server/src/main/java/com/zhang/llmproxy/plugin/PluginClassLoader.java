package com.zhang.llmproxy.plugin;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;

/**
 * 插件类加载器，每个插件 jar 一个实例。
 * <p>
 * 采用标准的 parent-first 委派：插件可以看到宿主的所有类（plugin-api、jackson、servlet-api 等，
 * 由宿主统一提供版本），宿主则看不到插件里的类；每个 jar 独立一个加载器，插件之间互不可见，
 * 只能通过 plugin-api 交互。因此插件 jar 不应打包宿主已有的依赖
 */
public class PluginClassLoader extends URLClassLoader {

    public PluginClassLoader(File jar, ClassLoader parent) throws IOException {
        super(new URL[]{jar.toURI().toURL()}, parent);
    }

    static void closeQuietly(ClassLoader classLoader) {
        if (classLoader instanceof URLClassLoader) {
            try {
                ((URLClassLoader) classLoader).close();
            } catch (IOException e) {
                // 关闭失败只说明 jar 文件句柄暂时没有释放，不影响代理运行
            }
        }
    }
}
