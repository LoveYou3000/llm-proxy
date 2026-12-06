package com.zhang.llmproxy.plugin;

import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.plugin.api.LlmProxyPlugin;
import com.zhang.llmproxy.plugin.api.PluginRejectionException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

/**
 * 插件机制的核心：启动时发现并加载所有插件，把请求/响应钩子按顺序分发给它们。
 * <p>
 * 插件有两个来源：
 * <ul>
 *   <li>插件目录（{@code llm-proxy.plugins.directory}，默认 ./plugins）下的每个 jar，通过
 *       ServiceLoader 发现（注册文件 META-INF/services/com.zhang.llmproxy.plugin.api.LlmProxyPlugin），
 *       每个 jar 一个独立的 {@link PluginClassLoader}，与宿主 parent-first 共享</li>
 *   <li>Spring 容器里实现了 LlmProxyPlugin 的 bean，主要用于测试和进程内扩展</li>
 * </ul>
 * <p>
 * 容错原则：单个插件加载、初始化或钩子执行失败只影响它自己（记录日志后跳过/忽略），
 * 绝不中断代理转发；唯一例外是 onRequest 里抛出的 {@link PluginRejectionException}，
 * 表示插件主动拒绝请求，会向上传递并由转发流程回写给客户端。
 * <p>
 * 插件在启动时一次性加载，jar 的增删改需重启生效
 */
@Slf4j
@Service
public class PluginManager {

    @Autowired
    LlmProxyProperties properties;

    /**
     * 容器内注册的插件 bean；required=false 允许一个也没有。包私有便于测试直接注入
     */
    @Autowired(required = false)
    List<LlmProxyPlugin> beanPlugins;

    private volatile List<PluginHolder> plugins = Collections.emptyList();

    /**
     * 本次加载为插件 jar 创建的类加载器；destroy 时统一关闭。包私有便于测试断言
     */
    volatile List<ClassLoader> classLoaders = Collections.emptyList();

    /**
     * 是否加载了任何插件。没有插件时转发流程完全走原来的路径，零额外开销
     */
    public boolean available() {
        return !plugins.isEmpty();
    }

    /**
     * 已加载插件的信息，用于启动日志与管理类扩展
     */
    public List<PluginDescriptor> descriptors() {
        List<PluginDescriptor> descriptors = new ArrayList<>();
        for (PluginHolder holder : plugins) {
            descriptors.add(new PluginDescriptor(holder.getPlugin().name(), holder.getPlugin().order(),
                    holder.getPlugin().getClass().getName(), holder.getSource()));
        }
        return descriptors;
    }

    /**
     * 请求钩子。{@link PluginRejectionException} 原样上抛，由调用方回写错误并结束转发
     */
    public void onRequest(PluginExchangeImpl exchange, ObjectNode body) {
        for (PluginHolder holder : plugins) {
            try {
                holder.getPlugin().onRequest(exchange, body);
            } catch (PluginRejectionException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("插件 onRequest 执行失败，已忽略 plugin={} model={}",
                        holder.getPlugin().name(), exchange.getModel(), e);
            }
        }
    }

    /**
     * 上游请求头钩子。插件异常一律忽略（请求照常发出）
     */
    public void onUpstreamRequest(PluginExchangeImpl exchange, Map<String, String> headers) {
        for (PluginHolder holder : plugins) {
            try {
                holder.getPlugin().onUpstreamRequest(exchange, headers);
            } catch (RuntimeException e) {
                log.warn("插件 onUpstreamRequest 执行失败，已忽略 plugin={} provider={}",
                        holder.getPlugin().name(), exchange.getProvider(), e);
            }
        }
    }

    /**
     * 完整响应钩子。插件异常一律忽略（响应已经从上游拿回来了，无法回退）
     */
    public void onResponse(PluginExchangeImpl exchange, ObjectNode response) {
        for (PluginHolder holder : plugins) {
            try {
                holder.getPlugin().onResponse(exchange, response);
            } catch (RuntimeException e) {
                log.warn("插件 onResponse 执行失败，已忽略 plugin={} provider={}",
                        holder.getPlugin().name(), exchange.getProvider(), e);
            }
        }
    }

    /**
     * 流式 chunk 钩子。返回 false 表示任一插件要求丢弃该 chunk
     */
    public boolean onResponseChunk(PluginExchangeImpl exchange, ObjectNode chunk) {
        boolean keep = true;
        for (PluginHolder holder : plugins) {
            try {
                if (!holder.getPlugin().onResponseChunk(exchange, chunk)) {
                    keep = false;
                }
            } catch (RuntimeException e) {
                log.warn("插件 onResponseChunk 执行失败，已忽略 plugin={} provider={}",
                        holder.getPlugin().name(), exchange.getProvider(), e);
            }
        }
        return keep;
    }

    @PostConstruct
    public void load() {
        LlmProxyProperties.Plugins cfg = properties.getPlugins();
        if (!cfg.isEnabled()) {
            log.info("插件机制已禁用（llm-proxy.plugins.enabled=false）");
            return;
        }
        List<Discovered> found = new ArrayList<>();
        if (beanPlugins != null) {
            for (LlmProxyPlugin bean : beanPlugins) {
                found.add(new Discovered(bean, "spring-bean", null));
            }
        }
        List<ClassLoader> loaders = new ArrayList<>();
        scanDirectory(cfg, found, loaders);
        this.classLoaders = Collections.unmodifiableList(loaders);

        // 先按 order 排序再 init，让初始化顺序与钩子执行顺序一致
        found.sort(discoveryOrder());
        List<PluginHolder> loaded = init(found, cfg);
        this.plugins = Collections.unmodifiableList(loaded);
        logLoadResult(loaded);
    }

    @PreDestroy
    public void destroy() {
        List<PluginHolder> holders = plugins;
        plugins = Collections.emptyList();
        for (int i = holders.size() - 1; i >= 0; i--) {
            PluginHolder holder = holders.get(i);
            try {
                holder.getPlugin().destroy();
            } catch (RuntimeException e) {
                log.warn("插件 destroy 执行失败 plugin={}", safeName(holder.getPlugin()), e);
            }
        }
        for (ClassLoader classLoader : classLoaders) {
            PluginClassLoader.closeQuietly(classLoader);
        }
        classLoaders = Collections.emptyList();
    }

    /**
     * 扫描插件目录。目录不存在时自动创建；单个 jar 有问题（损坏、没有注册文件、类缺失）只记日志，不影响其余插件
     */
    private void scanDirectory(LlmProxyProperties.Plugins cfg, List<Discovered> found, List<ClassLoader> loaders) {
        File directory = new File(cfg.getDirectory());
        if (!directory.exists() && !directory.mkdirs()) {
            log.warn("插件目录无法创建 {}", cfg.getDirectory());
            return;
        }
        File[] jars = directory.listFiles((dir, name) -> name.toLowerCase(Locale.ROOT).endsWith(".jar"));
        if (jars == null) {
            log.warn("插件目录不可读 {}", cfg.getDirectory());
            return;
        }
        Arrays.sort(jars);
        for (File jar : jars) {
            PluginClassLoader classLoader;
            try {
                classLoader = new PluginClassLoader(jar, getClass().getClassLoader());
            } catch (IOException e) {
                log.error("插件 jar 无法读取，已跳过 {}", jar.getName(), e);
                continue;
            }
            loaders.add(classLoader);
            try {
                for (LlmProxyPlugin plugin : ServiceLoader.load(LlmProxyPlugin.class, classLoader)) {
                    found.add(new Discovered(plugin, jar.getAbsolutePath(), classLoader));
                }
            } catch (RuntimeException | Error e) {
                // jar 损坏、注册文件指向不存在的类等都在这里暴露
                log.error("插件 jar 加载失败，已跳过 {}", jar.getName(), e);
            }
        }
    }

    /**
     * 过滤禁用名单，逐个 init；init 失败的插件不参与执行
     */
    private List<PluginHolder> init(List<Discovered> found, LlmProxyProperties.Plugins cfg) {
        List<PluginHolder> loaded = new ArrayList<>();
        Set<String> disabled = new HashSet<>(cfg.getDisabled());
        for (Discovered discovered : found) {
            LlmProxyPlugin plugin = discovered.plugin;
            String name = safeName(plugin);
            if (disabled.contains(name)) {
                log.info("插件已按配置禁用 plugin={} source={}", name, discovered.source);
                continue;
            }
            try {
                plugin.init(PluginContextImpl.of(name, properties));
            } catch (RuntimeException | Error e) {
                log.error("插件 init 失败，已跳过 plugin={} source={}", name, discovered.source, e);
                continue;
            }
            loaded.add(new PluginHolder(plugin, discovered.classLoader, discovered.source));
        }
        return loaded;
    }

    /**
     * 插件的固定执行顺序：order() 升序，再按插件名、类名稳定排序
     */
    private static Comparator<Discovered> discoveryOrder() {
        return Comparator.comparingInt((Discovered discovered) -> discovered.plugin.order())
                .thenComparing(discovered -> safeName(discovered.plugin))
                .thenComparing(discovered -> discovered.plugin.getClass().getName());
    }

    /**
     * 发现的一个插件实例：来自容器或某个 jar，jar 来源记住了自己的类加载器
     */
    private static final class Discovered {
        final LlmProxyPlugin plugin;
        final String source;
        final ClassLoader classLoader;

        Discovered(LlmProxyPlugin plugin, String source, ClassLoader classLoader) {
            this.plugin = plugin;
            this.source = source;
            this.classLoader = classLoader;
        }
    }

    private static String safeName(LlmProxyPlugin plugin) {
        try {
            String name = plugin.name();
            return name == null ? plugin.getClass().getSimpleName() : name;
        } catch (RuntimeException e) {
            return plugin.getClass().getSimpleName();
        }
    }

    private static void logLoadResult(List<PluginHolder> loaded) {
        if (loaded.isEmpty()) {
            log.info("没有加载任何插件（目录 llm-proxy.plugins.directory 下没有可用的插件 jar）");
            return;
        }
        StringBuilder summary = new StringBuilder();
        for (PluginHolder holder : loaded) {
            if (summary.length() > 0) {
                summary.append(", ");
            }
            summary.append(safeName(holder.getPlugin()))
                    .append("(order=").append(holder.getPlugin().order())
                    .append(", from=").append(holder.getSource()).append(")");
        }
        log.info("已加载 {} 个插件: {}", loaded.size(), summary);
    }
}
