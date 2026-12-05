package com.zhang.llmproxy.controller;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.common.ApiErrors;
import com.zhang.llmproxy.common.ClientFormat;
import com.zhang.llmproxy.common.HttpResponses;
import com.zhang.llmproxy.router.ProxyConfig;
import com.zhang.llmproxy.router.RouterRegistry;
import com.zhang.llmproxy.util.JsonUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * 模型列表。OpenAI 与 Anthropic 两种规范的客户端都会请求 /v1/models，按请求头判断该返回哪种格式
 */
@RestController
public class ModelController {

    @Autowired
    private RouterRegistry routerRegistry;

    /**
     * 返回配置中全部客户端可见的模型名（name 与 alias 的并集，已排序去重）
     */
    @GetMapping(value = "/v1/models")
    public void models(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ProxyConfig config = routerRegistry.current();
        ClientFormat format = ClientFormat.detect(request);
        List<String> models = config.getRoutingTable().getModels();
        ArrayNode data = JsonUtils.array();
        for (String model : models) {
            data.add(format == ClientFormat.ANTHROPIC ? anthropicModel(model, config) : openAiModel(model, config));
        }
        ObjectNode body = JsonUtils.object();
        if (format == ClientFormat.ANTHROPIC) {
            body.set("data", data);
            body.put("first_id", models.isEmpty() ? null : models.get(0));
            body.put("last_id", models.isEmpty() ? null : models.get(models.size() - 1));
            body.put("has_more", false);
        } else {
            body.put("object", "list");
            body.set("data", data);
        }
        HttpResponses.writeJson(response, 200, body);
    }

    @GetMapping(value = "/v1/models/{id}")
    public void model(@PathVariable("id") String id, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        ProxyConfig config = routerRegistry.current();
        ClientFormat format = ClientFormat.detect(request);
        if (!config.getRoutingTable().getModels().contains(id)) {
            ApiErrors.write(response, format, ApiErrors.modelNotFound(id));
            return;
        }
        HttpResponses.writeJson(response, 200,
                format == ClientFormat.ANTHROPIC ? anthropicModel(id, config) : openAiModel(id, config));
    }

    private static ObjectNode openAiModel(String id, ProxyConfig config) {
        ObjectNode model = JsonUtils.object();
        model.put("id", id);
        model.put("object", "model");
        model.put("created", config.getCreatedAtMillis() / 1000);
        model.put("owned_by", "llm-proxy");
        return model;
    }

    private static ObjectNode anthropicModel(String id, ProxyConfig config) {
        ObjectNode model = JsonUtils.object();
        model.put("type", "model");
        model.put("id", id);
        model.put("display_name", id);
        model.put("created_at", Instant.ofEpochMilli(config.getCreatedAtMillis()).toString());
        return model;
    }
}
