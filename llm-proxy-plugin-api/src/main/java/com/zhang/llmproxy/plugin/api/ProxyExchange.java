package com.zhang.llmproxy.plugin.api;

import javax.servlet.http.HttpServletRequest;
import java.util.Map;

/**
 * 一次代理请求的只读视图 + 插件级暂存区，贯穿同一请求的所有钩子。
 * <p>
 * 暂存区 {@link #attributes()} 可用于在 onRequest 与 onResponse/onResponseChunk 之间传递状态
 * （例如请求钩子里记下开始时间，响应钩子里计算耗时）
 */
public interface ProxyExchange {

    /**
     * 客户端使用的 API 规范
     */
    ProxyFormat getFormat();

    /**
     * 客户端请求的模型名。onRequest 钩子修改 body 的 model 字段后，这里返回修改后的名字
     */
    String getModel();

    /**
     * 客户端是否要求流式响应
     */
    boolean isStream();

    /**
     * 本次命中的上游名称。请求钩子阶段还没有挑选上游，返回 null
     */
    String getProvider();

    /**
     * 上游真实的模型名（配置里 name 字段，与客户端使用的 alias 区分）。请求钩子阶段返回 null
     */
    String getUpstreamModel();

    /**
     * 客户端请求的方法（GET/POST 等）
     */
    String getMethod();

    /**
     * 客户端请求的 URI（不含查询串）
     */
    String getRequestUri();

    /**
     * 客户端请求头。头名称不区分大小写，与 Servlet 规范一致
     */
    String getHeader(String name);

    /**
     * 请求级暂存区，每个请求新建，插件间与钩子间共享。请使用插件名作为 key 的前缀避免冲突
     */
    Map<String, Object> attributes();

    /**
     * 便于实现方桥接 Servlet 请求。插件一般不需要使用
     */
    HttpServletRequest rawRequest();
}
