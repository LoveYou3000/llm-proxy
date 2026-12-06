package com.zhang.llmproxy.plugin.api;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * llm-proxy 插件接口。插件是一个独立的 jar 包，通过 {@code META-INF/services/com.zhang.llmproxy.plugin.api.LlmProxyPlugin}
 * （标准的 ServiceLoader 注册文件）声明实现类，代理服务启动时从插件目录加载。
 * <p>
 * 所有方法都有默认实现，插件按需覆写即可：
 * <ul>
 *   <li>{@link #onRequest}：请求转发到上游之前，可修改请求体，也可抛出 {@link PluginRejectionException} 拒绝请求</li>
 *   <li>{@link #onUpstreamRequest}：每次尝试访问上游之前，可增删改发往上游的请求头</li>
 *   <li>{@link #onResponse}：上游成功返回完整响应之后、写回客户端之前，可修改响应</li>
 *   <li>{@link #onResponseChunk}：流式响应的每个 chunk 事件，可修改或丢弃</li>
 * </ul>
 * <p>
 * 数据格式契约：
 * <ul>
 *   <li>{@link #onRequest} 看到的是<b>客户端使用的规范</b>（OpenAI 或 Anthropic，见 {@link ProxyExchange#getFormat()}），
 *       此时请求还没有被转换为上游格式</li>
 *   <li>{@link #onResponse} / {@link #onResponseChunk} 看到的是<b>内部统一的 OpenAI 规范</b>
 *       （chat.completion 对象 / chat.completion.chunk 事件），如果客户端使用 Anthropic 规范，
 *       转换发生在钩子之后。上游模型名可从 {@link ProxyExchange#getUpstreamModel()} 获得</li>
 * </ul>
 * <p>
 * 钩子里抛出的普通异常会被代理捕获并记录（不影响转发，fail-open），只有 {@link #onRequest} 里抛出的
 * {@link PluginRejectionException} 会被当作“拒绝请求”回写给客户端。
 */
public interface LlmProxyPlugin {

    /**
     * 插件标识，用于启动日志、{@code llm-proxy.plugins.disabled} 禁用名单和插件配置的命名空间
     */
    String name();

    /**
     * 执行顺序，越小越先执行；相同顺序时按插件名排序。默认 0
     */
    default int order() {
        return 0;
    }

    /**
     * 代理启动、插件实例创建之后调用一次。init 抛出异常时该插件被跳过，不影响代理启动
     */
    default void init(PluginContext context) {
    }

    /**
     * 代理关闭时调用一次，用于释放插件持有的资源
     */
    default void destroy() {
    }

    /**
     * 请求钩子：代理解析出请求体、确定 model 与 stream 之后、挑选上游之前调用。
     * <p>
     * 可以原地修改 body（包括 {@code model} 字段——修改后会按新的模型名路由）；
     * 抛出 {@link PluginRejectionException} 可以拒绝请求，代理会把状态码与消息回写给客户端
     */
    default void onRequest(ProxyExchange exchange, ObjectNode body) {
    }

    /**
     * 上游请求钩子：代理向某个上游发起 POST 之前调用。故障转移会逐个尝试多个上游，
     * <b>每次尝试都会触发</b>本钩子（可通过 {@link ProxyExchange#getProvider()} 区分目标上游）。
     * <p>
     * headers 是代理按上游配置构造好的最终请求头（Authorization 来自上游 api-key 配置、
     * 上游的 headers 配置项、Content-Type、Accept），<b>大小写不敏感</b>，可原地修改：
     * {@code put} 覆盖同名头（包括 Authorization，可用于按请求注入凭证）、{@code remove} 删除。
     * 客户端发来的请求头不在其中（代理不透传客户端请求头）。
     * <p>
     * 钩子里抛出的异常按普通插件错误处理（记录日志、忽略，请求照常发出）
     */
    default void onUpstreamRequest(ProxyExchange exchange, Map<String, String> headers) {
    }

    /**
     * 完整响应钩子：上游成功返回、代理校验通过之后，把内部 OpenAI 规范的响应对象交给插件，
     * 可原地修改。仅非流式响应（以及“要求流式但上游返回了完整 JSON”的场景）会触发
     */
    default void onResponse(ProxyExchange exchange, ObjectNode response) {
    }

    /**
     * 流式 chunk 钩子：流式响应的每个 OpenAI 规范 chunk 事件调用（提交响应前攒下的事件也会逐个经过本钩子）。
     * <p>
     * 可原地修改 chunk；返回 {@code false} 丢弃该 chunk。注意：如果客户端使用 Anthropic 规范，
     * chunk 随后会进入有状态的流转换器，丢弃 message_start 等结构性事件可能破坏转换，
     * 这类插件应当只丢弃携带内容的 chunk
     */
    default boolean onResponseChunk(ProxyExchange exchange, ObjectNode chunk) {
        return true;
    }
}
