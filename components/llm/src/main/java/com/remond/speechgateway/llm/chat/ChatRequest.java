package com.remond.speechgateway.llm.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 模型协议差异集中在组件内部。界面、电话和账本都不拼供应商参数。 */
final class ChatRequest {
    private ChatRequest() {}

    static byte[] encode(ObjectMapper json, URI endpoint, String model, int limit, boolean disableThinking,
                         List<Map<String,String>> messages) throws IOException {
        return encode(json,"api.openai.com".equalsIgnoreCase(endpoint.getHost()),model,limit,disableThinking,messages);
    }

    static byte[] encode(ObjectMapper json, boolean openai, String model, int limit, boolean disableThinking,
                         List<Map<String,String>> messages) throws IOException {
        if (messages.isEmpty() || messages.size()>22) throw new IOException("文字上下文越界");
        Map<String,Object> body=new LinkedHashMap<>();
        body.put("model",model);
        body.put("messages",messages);
        body.put("stream",true);
        body.put("stream_options", Map.of("include_usage",true));
        if (openai) {
            body.put("max_completion_tokens",limit);
            if (disableThinking) body.put("reasoning_effort","none");
            body.put("store",false);
        } else {
            body.put("max_tokens",limit);
            if (disableThinking) body.put("thinking",Map.of("type","disabled"));
        }
        byte[] data=json.writeValueAsBytes(body);
        if (data.length>131072) throw new IOException("文字请求过长");
        return data;
    }
}
