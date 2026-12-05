package com.zhang.llmproxy.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * llm-proxy 的 Spring 装配
 */
@Configuration
@EnableConfigurationProperties(LlmProxyProperties.class)
public class LlmProxyConfiguration implements WebMvcConfigurer {

    /**
     * 对外开放 CORS，方便浏览器里的页面直接调用；管理端点（/actuator）不在开放范围内
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/v1/**")
                .allowedOrigins("*")
                .allowedMethods("GET", "POST", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("X-LLM-Proxy-Provider")
                .maxAge(3600);
    }
}
