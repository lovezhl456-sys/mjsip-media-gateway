package com.remond.speechgateway.llm.chat;

import java.io.IOException;
import java.net.URI;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpPost;

/** 网关按工作流分发。计价、协议编码和事件核验始终以实际供应商和型号为准。 */
record GatewayBinding(String workflow,String provider) {
    GatewayBinding {
        if (workflow==null || !workflow.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}") || !("openai".equals(provider) || "qwen-phone".equals(provider)))
            throw new IllegalArgumentException("工作流或供应商无效");
    }

    void check(URI endpoint,String model) {
        if (endpoint.getPort()<1024 || endpoint.getPort()>65535
                || !endpoint.toASCIIString().equals("http://127.0.0.1:"+endpoint.getPort()+"/v1/chat/completions")
                || !model.matches("[a-zA-Z0-9][a-zA-Z0-9_.:/-]{0,127}"))
            throw new IllegalArgumentException("网关地址或型号无效");
    }

    void bind(HttpPost request,String model) {
        request.setHeader("X-Gateway-Expected-Model",model);
        request.setHeader("X-Gateway-Expected-Provider",provider);
    }

    private static String header(HttpResponse response,String field) throws IOException {
        var values=response.getHeaders("X-Gateway-"+field);
        if (values.length!=1) throw new IOException("网关回执缺失或重复");
        return values[0].getValue();
    }

    // 全局版本可由其他项目发布而变化。绑定由固定的供应商、工作流和型号共同核对。
    Boolean verify(HttpResponse response,String model) throws IOException {
        if (!workflow.equals(header(response,"Workflow")) || !provider.equals(header(response,"Provider"))
                || !model.equals(header(response,"Model")) || !header(response,"Revision").matches("[1-9][0-9]{0,17}"))
            throw new IOException("网关绑定与本通计价配置不符");
        var reuse=response.getHeaders("X-Gateway-Upstream-Reused");
        if (reuse.length!=1) return null;
        return switch (reuse[0].getValue()) {
            case "true" -> true;
            case "false" -> false;
            default -> null;
        };
    }
}
