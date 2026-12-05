package com.zhang.llmproxy.config;

import com.zhang.llmproxy.router.RouterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.PropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.IOException;
import java.net.URL;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 配置热更新：定期检查外部配置文件（application.yaml 等）是否变化，有变化就重新读取并整体替换路由表。
 * <p>
 * 重新读取时复用 Spring Boot 自己的配置加载流程（{@link ConfigDataEnvironmentPostProcessor#applyTo}），
 * 所以 profile、spring.config.import、占位符等行为与启动时一致；只有 llm-proxy 下的配置会被重新绑定，
 * 其它配置（端口、线程池等）修改后仍需重启
 */
@Slf4j
@Component
public class ConfigReloader {

    /**
     * Spring Boot 加载配置文件时，给对应 PropertySource 起的名字以该前缀开头
     */
    private static final String CONFIG_DATA_SOURCE_PREFIX = "Config resource '";

    /**
     * Spring Boot 挂在 Environment 最前面的配置属性适配器（ConfigurationPropertySources.ATTACHED_PROPERTY_SOURCE_NAME）的名字。
     * 它包装的是当前 Environment，不能复制到新的 Environment 里
     */
    private static final String ATTACHED_PROPERTY_SOURCE_NAME = "configurationProperties";

    private static final Pattern CONFIG_FILE_NAME = Pattern.compile(".*\\.(ya?ml|properties)$", Pattern.CASE_INSENSITIVE);

    /**
     * 检查配置文件是否变化的间隔
     */
    private static final long POLL_INTERVAL_MILLIS = 2000;

    /**
     * 发现变化后等待文件写完的时间
     */
    private static final long QUIET_PERIOD_MILLIS = 400;

    private static final int MAX_LOAD_ATTEMPTS = 3;
    private static final long RETRY_DELAY_MILLIS = 1000;

    @Autowired
    private ConfigurableEnvironment environment;

    @Autowired
    private RouterRegistry routerRegistry;

    private volatile Set<Path> watchedDirectories = Collections.emptySet();
    private volatile boolean running;
    private Thread worker;

    @PostConstruct
    public void start() {
        Set<Path> directories = configFileDirectories(environment.getPropertySources());
        if (directories.isEmpty()) {
            log.info("未找到外部的配置文件（例如 ./config/application.yaml），配置热更新未启用，修改配置后需重启生效");
            return;
        }
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (isConfigDataSource(source.getName())) {
                log.debug("已加载的配置文件: {}", source.getName());
            }
        }
        watchedDirectories = directories;
        running = true;
        worker = new Thread(this::watchLoop, "llm-proxy-config-reloader");
        worker.setDaemon(true);
        worker.start();
        log.info("配置热更新已启用，正在监听: {}", directories);
    }

    @PreDestroy
    public void stop() {
        running = false;
        Thread thread = worker;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void watchLoop() {
        Map<Path, Long> last = snapshot(watchedDirectories);
        while (running) {
            if (!sleep(POLL_INTERVAL_MILLIS)) {
                return;
            }
            Map<Path, Long> current = snapshot(watchedDirectories);
            if (current.equals(last)) {
                continue;
            }
            sleep(QUIET_PERIOD_MILLIS);
            last = snapshot(watchedDirectories);
            for (int attempt = 1; attempt <= MAX_LOAD_ATTEMPTS; attempt++) {
                if (reload()) {
                    break;
                }
                sleep(RETRY_DELAY_MILLIS);
            }
        }
    }

    /**
     * 重新读取配置文件并应用。读取或校验失败时保留当前配置并返回 false
     */
    public boolean reload() {
        try {
            StandardEnvironment fresh = loadFreshEnvironment();
            Set<Path> directories = configFileDirectories(fresh.getPropertySources());
            if (directories.isEmpty()) {
                // 配置文件被删除或移走。不能当成“没有配置任何上游”，否则路由表会被清空
                throw new IllegalStateException("外部配置文件不存在（被删除或移走？）");
            }
            LlmProxyProperties reloaded = bind(fresh);
            routerRegistry.replace(reloaded);
            watchedDirectories = directories;
            return true;
        } catch (Exception e) {
            log.error("重新加载配置失败，继续使用之前的配置: {}", rootMessage(e));
            return false;
        }
    }

    /**
     * 构造一个只用于读取配置的 Environment：复制当前 Environment 里除配置文件之外的所有属性源
     * （命令行、环境变量、系统属性等，保持原有优先级），再让 Spring Boot 重新加载配置文件
     */
    private StandardEnvironment loadFreshEnvironment() {
        Set<String> configDataSources = new LinkedHashSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (isConfigDataSource(source.getName())) {
                configDataSources.add(source.getName());
            }
        }
        StandardEnvironment fresh = new StandardEnvironment();
        MutablePropertySources sources = fresh.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!configDataSources.contains(source.getName())
                    && !ATTACHED_PROPERTY_SOURCE_NAME.equals(source.getName())) {
                sources.addLast(source);
            }
        }
        ConfigDataEnvironmentPostProcessor.applyTo(fresh, new DefaultResourceLoader(getClass().getClassLoader()), null);
        return fresh;
    }

    private static LlmProxyProperties bind(ConfigurableEnvironment env) {
        Binder binder = new Binder(ConfigurationPropertySources.get(env),
                new PropertySourcesPlaceholdersResolver(env), ApplicationConversionService.getSharedInstance());
        return binder.bind("llm-proxy", Bindable.of(LlmProxyProperties.class)).orElseGet(LlmProxyProperties::new);
    }

    private static boolean isConfigDataSource(String propertySourceName) {
        return propertySourceName.startsWith(CONFIG_DATA_SOURCE_PREFIX);
    }

    /**
     * 找出配置文件所在的外部目录。classpath 里的配置文件无法热更新，会被忽略
     */
    static Set<Path> configFileDirectories(PropertySources sources) {
        Set<Path> directories = new LinkedHashSet<>();
        for (PropertySource<?> source : sources) {
            Path file = configFileOf(source.getName());
            if (file != null) {
                Path parent = file.toAbsolutePath().normalize().getParent();
                if (parent != null) {
                    directories.add(parent);
                }
            }
        }
        return directories;
    }

    /**
     * Spring Boot 给配置文件的 PropertySource 起名为 "Config resource '&lt;资源描述&gt;' via location '&lt;位置&gt;'"，
     * 这里从资源描述里解析出外部文件的路径，不是文件的话返回 null
     */
    static Path configFileOf(String propertySourceName) {
        if (!isConfigDataSource(propertySourceName)) {
            return null;
        }
        int end = propertySourceName.lastIndexOf("' via location '");
        if (end < 0) {
            return null;
        }
        String resource = propertySourceName.substring(CONFIG_DATA_SOURCE_PREFIX.length(), end);
        String location = null;
        if (resource.startsWith("file [") && resource.endsWith("]")) {
            location = resource.substring("file [".length(), resource.length() - 1);
        } else if (resource.startsWith("URL [") && resource.endsWith("]")) {
            location = resource.substring("URL [".length(), resource.length() - 1);
        }
        if (location == null || location.trim().isEmpty()) {
            return null;
        }
        try {
            return location.startsWith("file:") ? Paths.get(new URL(location).toURI()) : Paths.get(location);
        } catch (Exception e) {
            log.debug("无法解析配置文件路径: {}", resource, e);
            return null;
        }
    }

    /**
     * 目录下所有配置类文件的 修改时间 + 大小 快照
     */
    private static Map<Path, Long> snapshot(Set<Path> directories) {
        Map<Path, Long> snapshot = new TreeMap<>();
        for (Path directory : directories) {
            if (!Files.isDirectory(directory)) {
                continue;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
                for (Path file : stream) {
                    if (!CONFIG_FILE_NAME.matcher(file.getFileName().toString()).matches() || !Files.isRegularFile(file)) {
                        continue;
                    }
                    try {
                        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
                        snapshot.put(file, attributes.lastModifiedTime().toMillis() * 1000 + attributes.size());
                    } catch (IOException e) {
                        log.debug("读取配置文件属性失败: {}", file, e);
                    }
                }
            } catch (IOException e) {
                log.debug("读取配置目录失败: {}", directory, e);
            }
        }
        return snapshot;
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 最底层异常的信息，压成一行
     */
    private static String rootMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        // YAML 语法错误：SnakeYAML 的异常信息里带多行的源码片段和 ^ 指示符，只取问题描述和出错位置
        if (root instanceof MarkedYAMLException) {
            return describe((MarkedYAMLException) root);
        }
        String message = root.getMessage();
        return message == null || message.trim().isEmpty() ? root.toString() : message.trim().replaceAll("\\s+", " ");
    }

    private static String describe(MarkedYAMLException e) {
        Mark mark = e.getProblemMark() != null ? e.getProblemMark() : e.getContextMark();
        String position = mark == null ? "" : "（第 " + (mark.getLine() + 1) + " 行第 " + (mark.getColumn() + 1) + " 列）";
        String context = e.getContext() == null ? "" : e.getContext() + "：";
        return context + e.getProblem() + position;
    }
}
