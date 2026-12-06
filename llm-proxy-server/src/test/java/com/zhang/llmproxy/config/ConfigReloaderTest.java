package com.zhang.llmproxy.config;

import com.zhang.llmproxy.metrics.ProxyMetrics;
import com.zhang.llmproxy.router.ProxyConfig;
import com.zhang.llmproxy.router.RouterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.env.MockPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 热更新时的重新加载：复用 Spring Boot 的配置加载流程读取外部文件，重新绑定后替换路由表；
 * 文件非法或不存在时保留之前的配置
 */
class ConfigReloaderTest {

    @TempDir
    Path directory;

    private RouterRegistry registry;

    private ConfigReloader reloader;

    @BeforeEach
    void setUp() {
        registry = new RouterRegistry();
        // 没有注入 MeterRegistry 的 ProxyMetrics，所有方法都是空操作
        ReflectionTestUtils.setField(registry, "metrics", new ProxyMetrics());
        // 只从临时目录读取配置，不读测试 classpath 里的 application.yaml
        reloader = reloaderWith("spring.config.location", "optional:file:" + directory.toAbsolutePath() + "/");
    }

    private ConfigReloader reloaderWith(String springProperty, Object value) {
        ConfigurableEnvironment environment = new StandardEnvironment();
        Map<String, Object> properties = new HashMap<>();
        properties.put(springProperty, value);
        environment.getPropertySources().addFirst(new MapPropertySource("test", properties));

        ConfigReloader created = new ConfigReloader();
        ReflectionTestUtils.setField(created, "environment", environment);
        ReflectionTestUtils.setField(created, "routerRegistry", registry);
        return created;
    }

    @Test
    void reloadBindsTheCurrentFileContent() throws IOException {
        write("llm-proxy:\n"
                + "  api-keys: [\"sk-one\"]\n"
                + "  providers:\n"
                + "    - name: \"first\"\n"
                + "      base-url: \"http://first.example/v1\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n");
        assertTrue(reloader.reload());

        ProxyConfig first = registry.current();
        assertEquals(new LinkedHashSet<>(Collections.singletonList("sk-one")), first.getApiKeys());
        assertEquals(Collections.singletonList("first"), new ArrayList<>(first.getRoutingTable().getProviders().keySet()));
        assertEquals(Collections.singletonList("m"), first.getRoutingTable().getModels());
        assertEquals("http://first.example/v1/chat/completions",
                first.getRoutingTable().candidates("m").get(0).getProvider().getUrl());

        // 改 Key、加别名、再加一个模型：重新加载后绑定到新的内容
        write("llm-proxy:\n"
                + "  api-keys: [\"sk-two\"]\n"
                + "  providers:\n"
                + "    - name: \"first\"\n"
                + "      base-url: \"http://first.example/v1\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n"
                + "          alias: \"alias-m\"\n"
                + "        - name: \"another\"\n");
        assertTrue(reloader.reload());

        ProxyConfig second = registry.current();
        assertEquals(new LinkedHashSet<>(Collections.singletonList("sk-two")), second.getApiKeys());
        assertEquals(Arrays.asList("alias-m", "another", "m"), second.getRoutingTable().getModels());
    }

    @Test
    void invalidEditsKeepThePreviousConfig() throws IOException {
        write("llm-proxy:\n"
                + "  providers:\n"
                + "    - name: \"first\"\n"
                + "      base-url: \"http://first.example/v1\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n");
        assertTrue(reloader.reload());
        ProxyConfig before = registry.current();

        // 上游名称重复
        write("llm-proxy:\n"
                + "  providers:\n"
                + "    - name: \"same\"\n"
                + "      base-url: \"http://one.example/v1\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n"
                + "    - name: \"same\"\n"
                + "      base-url: \"http://two.example/v1\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n");
        assertFalse(reloader.reload());

        // 缺少 base-url
        write("llm-proxy:\n"
                + "  providers:\n"
                + "    - name: \"no-url\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n");
        assertFalse(reloader.reload());

        // YAML 语法错误
        write("llm-proxy:\n"
                + "  providers: [\n");
        assertFalse(reloader.reload());

        assertSame(before, registry.current(), "三次失败的加载都不应改动当前配置");
    }

    @Test
    void removingTheFileKeepsThePreviousConfig() throws IOException {
        write("llm-proxy:\n"
                + "  providers:\n"
                + "    - name: \"first\"\n"
                + "      base-url: \"http://first.example/v1\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n");
        assertTrue(reloader.reload());
        ProxyConfig before = registry.current();

        // 先改名备份再修改是常见的操作，中间文件是不存在的
        Files.move(directory.resolve("application.yaml"), directory.resolve("application.yaml.bak"));
        assertFalse(reloader.reload());
        assertSame(before, registry.current(), "文件不存在时不能把路由表清空");

        Files.move(directory.resolve("application.yaml.bak"), directory.resolve("application.yaml"));
        assertTrue(reloader.reload());
    }

    @Test
    void additionalLocationFilesAreReloadedToo() throws IOException {
        Path local = Files.createDirectory(directory.resolve("local"));
        reloader = reloaderWith("spring.config.additional-location", "optional:file:" + local.toAbsolutePath() + "/");

        write("llm-proxy:\n"
                + "  providers:\n"
                + "    - name: \"in-classpath-dir\"\n"
                + "      base-url: \"http://ignored.example/v1\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n");
        Files.write(local.resolve("application.yaml"), ("" +
                "llm-proxy:\n"
                + "  providers:\n"
                + "    - name: \"private\"\n"
                + "      base-url: \"http://private.example/v1\"\n"
                + "      api-key: \"sk-private\"\n"
                + "      models:\n"
                + "        - name: \"m\"\n").getBytes(StandardCharsets.UTF_8));
        assertTrue(reloader.reload());
        // additional-location 的优先级高于 classpath 里的默认配置；临时目录本身不是默认位置，那里写的文件不会被加载
        ProxyConfig config = registry.current();
        assertEquals(Collections.singletonList("private"), new ArrayList<>(config.getRoutingTable().getProviders().keySet()));
        assertEquals("sk-private", config.getRoutingTable().candidates("m").get(0).getProvider().getApiKey());
    }

    @Test
    void onlyExternalConfigFilesAreWatched() {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addLast(new MapPropertySource("systemProperties", Collections.<String, Object>emptyMap()));
        sources.addLast(new MockPropertySource(
                "Config resource 'class path resource [application.yaml]' via location 'optional:classpath:/'"));
        String external = "Config resource 'file [/opt/app/config/application.yaml]' via location 'optional:file:./config/'";
        sources.addLast(new MockPropertySource(external));
        sources.addLast(new MockPropertySource(
                "Config resource 'URL [file:/opt/app/extra/app.properties]' via location 'optional:file:./extra/'"));

        assertEquals(new LinkedHashSet<>(Arrays.asList(Paths.get("/opt/app/config"), Paths.get("/opt/app/extra"))),
                ConfigReloader.configFileDirectories(sources));
        assertNull(ConfigReloader.configFileOf("systemProperties"));
        assertEquals(Paths.get("/opt/app/config/application.yaml"), ConfigReloader.configFileOf(external));
        assertNull(ConfigReloader.configFileOf("Config resource 'class path resource [application.yaml]' via location 'x'"));
    }

    private void write(String content) throws IOException {
        Files.write(directory.resolve("application.yaml"), content.getBytes(StandardCharsets.UTF_8));
    }
}
