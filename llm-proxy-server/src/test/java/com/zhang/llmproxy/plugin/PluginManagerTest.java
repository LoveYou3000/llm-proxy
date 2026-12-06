package com.zhang.llmproxy.plugin;

import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.plugin.api.PluginRejectionException;
import com.zhang.llmproxy.plugin.fixture.EchoPlugin;
import com.zhang.llmproxy.plugin.fixture.RecordingPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.servlet.http.HttpServletRequest;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 插件的发现（jar 目录 + SPI）、生命周期与钩子分发语义
 */
class PluginManagerTest {

    @TempDir
    File pluginDir;

    private LlmProxyProperties properties;

    @BeforeEach
    void setUp() {
        RecordingPlugin.resetGlobal();
        EchoPlugin.reset();
        properties = new LlmProxyProperties();
        properties.getPlugins().setDirectory(pluginDir.getAbsolutePath());
    }

    private PluginManager newManager() {
        PluginManager manager = new PluginManager();
        manager.properties = properties;
        return manager;
    }

    private static PluginExchangeImpl exchange() {
        return new PluginExchangeImpl(com.zhang.llmproxy.common.ClientFormat.OPENAI, emptyRequest());
    }

    /**
     * 模拟请求体解析后的状态（model 已就位）
     */
    private static PluginExchangeImpl exchange(String model) {
        PluginExchangeImpl view = exchange();
        view.update(model, false);
        return view;
    }

    // ---------------------------------------------------------------- 发现

    @Test
    void loadsPluginsFromJarDirectoryAndSkipsBrokenJar() throws IOException {
        PluginJarBuilder.build(pluginDir, "a-echo.jar", EchoPlugin.class);
        PluginJarBuilder.buildBroken(pluginDir, "b-broken.jar");

        PluginManager manager = newManager();
        manager.load();

        assertTrue(manager.available());
        List<PluginDescriptor> descriptors = manager.descriptors();
        assertEquals(1, descriptors.size());
        assertEquals("jar-plugin", descriptors.get(0).getName());
        assertEquals(5, descriptors.get(0).getOrder());
        assertTrue(descriptors.get(0).getSource().endsWith("a-echo.jar"));
        assertEquals(Arrays.asList("init", "onRequest"), echoEventsAfterDispatch(manager));
    }

    @Test
    void disabledPluginIsNotLoaded() throws IOException {
        PluginJarBuilder.build(pluginDir, "a-echo.jar", EchoPlugin.class);
        properties.getPlugins().setDisabled(Collections.singletonList("jar-plugin"));

        PluginManager manager = newManager();
        manager.load();

        assertFalse(manager.available());
        assertEquals(Collections.emptyList(), EchoPlugin.EVENTS);
    }

    @Test
    void pluginMechanismCanBeDisabledEntirely() {
        properties.getPlugins().setEnabled(false);

        PluginManager manager = newManager();
        manager.beanPlugins = Collections.singletonList(new RecordingPlugin("p", 0));
        manager.load();

        assertFalse(manager.available());
        assertTrue(RecordingPlugin.GLOBAL.isEmpty());
    }

    @Test
    void createsMissingPluginDirectory() {
        File missing = new File(pluginDir, "nested/plugins");
        properties.getPlugins().setDirectory(missing.getAbsolutePath());

        newManager().load();

        assertTrue(missing.isDirectory());
    }

    // ---------------------------------------------------------------- 生命周期

    @Test
    void initFailureSkipsPluginWithoutAffectingOthers() {
        RecordingPlugin bad = new RecordingPlugin("bad", 0).failOnInit();
        RecordingPlugin good = new RecordingPlugin("good", 1);

        PluginManager manager = newManager();
        manager.beanPlugins = Arrays.asList(bad, good);
        manager.load();

        assertTrue(manager.available());
        assertEquals(Arrays.asList("bad#init", "good#init"), RecordingPlugin.GLOBAL);
        manager.onRequest(exchange("m1"), body("m1"));
        assertEquals(Arrays.asList("bad#init", "good#init", "good#onRequest:m1"), RecordingPlugin.GLOBAL);
    }

    @Test
    void destroyRunsInReverseOrder() {
        RecordingPlugin first = new RecordingPlugin("first", 1);
        RecordingPlugin second = new RecordingPlugin("second", 2);

        PluginManager manager = newManager();
        manager.beanPlugins = Arrays.asList(second, first);
        manager.load();
        manager.destroy();

        assertEquals(Arrays.asList("first#init", "second#init", "second#destroy", "first#destroy"),
                RecordingPlugin.GLOBAL);
        assertFalse(manager.available());
    }

    @Test
    void jarClassLoaderIsClosedOnDestroy() throws IOException {
        PluginJarBuilder.build(pluginDir, "a-echo.jar", EchoPlugin.class);
        PluginManager manager = newManager();
        manager.load();
        ClassLoader loader = manager.classLoaders.get(0);

        manager.destroy();

        try {
            assertNull(loader.getResource("META-INF/services/com.zhang.llmproxy.plugin.api.LlmProxyPlugin"),
                    "关闭后 jar 里的资源不应再可读");
        } catch (IllegalStateException expected) {
            // 关闭后的类加载器查询资源也可能直接抛异常，两种表现都说明已经关闭
        }
    }

    // ---------------------------------------------------------------- 钩子分发

    @Test
    void hooksRunInOrderThenName() {
        RecordingPlugin c = new RecordingPlugin("same", 10);
        RecordingPlugin b = new RecordingPlugin("alpha", 10);
        RecordingPlugin a = new RecordingPlugin("early", -1);

        PluginManager manager = newManager();
        manager.beanPlugins = Arrays.asList(c, b, a);
        manager.load();
        manager.onRequest(exchange("m1"), body("m1"));

        assertEquals(Arrays.asList("early#init", "alpha#init", "same#init",
                "early#onRequest:m1", "alpha#onRequest:m1", "same#onRequest:m1"), RecordingPlugin.GLOBAL);
    }

    @Test
    void rejectionPropagatesAndStopsTheChain() {
        RecordingPlugin rejecting = new RecordingPlugin("rejector", 0).rejectRequests();
        RecordingPlugin later = new RecordingPlugin("later", 1);

        PluginManager manager = newManager();
        manager.beanPlugins = Arrays.asList(rejecting, later);
        manager.load();

        PluginRejectionException e = assertThrows(PluginRejectionException.class,
                () -> manager.onRequest(exchange("m1"), body("m1")));
        assertEquals(403, e.getStatus());
        assertEquals("插件拒绝了 m1", e.getMessage());
        assertEquals(Arrays.asList("rejector#init", "later#init", "rejector#onRequest:m1"), RecordingPlugin.GLOBAL);
    }

    @Test
    void responseFailureIsIgnoredAndDoesNotBreakOthers() {
        RecordingPlugin broken = new RecordingPlugin("broken", 0).failOnResponse();
        RecordingPlugin later = new RecordingPlugin("later", 1);

        PluginManager manager = newManager();
        manager.beanPlugins = Arrays.asList(broken, later);
        manager.load();

        manager.onResponse(exchange(), body("m1"));
        assertEquals(Arrays.asList("broken#init", "later#init", "broken#onResponse", "later#onResponse"),
                RecordingPlugin.GLOBAL);
    }

    @Test
    void chunkIsDroppedWhenAnyPluginReturnsFalse() {
        RecordingPlugin dropper = new RecordingPlugin("dropper", 0).dropChunks();
        RecordingPlugin later = new RecordingPlugin("later", 1);

        PluginManager manager = newManager();
        manager.beanPlugins = Arrays.asList(dropper, later);
        manager.load();

        assertFalse(manager.onResponseChunk(exchange(), body("m1")));
        assertEquals(Arrays.asList("dropper#init", "later#init", "dropper#onResponseChunk", "later#onResponseChunk"),
                RecordingPlugin.GLOBAL);
    }

    @Test
    void upstreamRequestHookRunsAndIsolatesFailures() {
        RecordingPlugin broken = new RecordingPlugin("broken", 0).failOnUpstreamRequest();
        RecordingPlugin later = new RecordingPlugin("later", 1);

        PluginManager manager = newManager();
        manager.beanPlugins = Arrays.asList(broken, later);
        manager.load();

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "application/json");
        manager.onUpstreamRequest(exchange("m1"), headers);

        assertEquals(Arrays.asList("broken#init", "later#init", "broken#onUpstreamRequest", "later#onUpstreamRequest"),
                RecordingPlugin.GLOBAL);
        assertEquals("later", headers.get("x-plugin"), "后执行的插件覆盖先执行的同名头");
    }

    @Test
    void pluginReadsItsOwnConfigNamespace() {
        Map<String, String> own = new LinkedHashMap<>();
        own.put("log-body", "true");
        own.put("other", "v");
        properties.getPlugins().getConfig().put("cfg-test", own);

        RecordingPlugin plugin = new RecordingPlugin("cfg-test", 0);
        PluginManager manager = newManager();
        manager.beanPlugins = Collections.singletonList(plugin);
        manager.load();

        assertNotNull(plugin.getContext());
        assertTrue(plugin.getContext().booleanConfig("log-body", false));
        assertEquals("v", plugin.getContext().config("other", "d"));
        assertEquals("d", plugin.getContext().config("missing", "d"));
        // 其他插件的命名空间互不可见：cfg-test 的 log-body=true 不应泄漏到 other-plugin
        RecordingPlugin other = new RecordingPlugin("other-plugin", 0);
        PluginManager manager2 = newManager();
        manager2.beanPlugins = Collections.singletonList(other);
        manager2.load();
        assertFalse(other.getContext().booleanConfig("log-body", false));
    }

    @Test
    void beanPluginsShareTheSingleInstance() {
        RecordingPlugin plugin = new RecordingPlugin("singleton", 0);

        PluginManager manager = newManager();
        manager.beanPlugins = Collections.singletonList(plugin);
        manager.load();

        assertSame(plugin, manager.beanPlugins.get(0));
        assertEquals("singleton", manager.descriptors().get(0).getName());
    }

    // ---------------------------------------------------------------- 工具

    private static List<String> echoEventsAfterDispatch(PluginManager manager) {
        manager.onRequest(exchange(), body("m"));
        return EchoPlugin.EVENTS;
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode body(String model) {
        com.fasterxml.jackson.databind.node.ObjectNode body = com.zhang.llmproxy.util.JsonUtils.object();
        body.put("model", model);
        return body;
    }

    private static HttpServletRequest emptyRequest() {
        return new org.springframework.mock.web.MockHttpServletRequest();
    }
}
