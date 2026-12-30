package com.remond.speechgateway.llm.turn;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.LanguageModel;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;

/** TEN Q4_K_M 的专用本机协议。只接受一条发言，只读取一个标签，永不向回答模型转发。 */
public final class LocalTenModel implements LanguageModel {
    private static final Set<String> LABELS=Set.of("finished","unfinished","wait");
    private final ObjectMapper json;
    private final String key, endpoint;
    private final CloseableHttpClient http;
    private final AtomicReference<Request> active=new AtomicReference<>();
    private final AtomicBoolean closed=new AtomicBoolean();

    public LocalTenModel(ObjectMapper json,int port,String key) {
        if (port<1024 || port>65535 || key==null || !key.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("本地判轮配置无效");
        this.json=json;
        this.key=key;
        endpoint="http://127.0.0.1:"+port+"/completion";
        var limits=RequestConfig.custom().setConnectionRequestTimeout(40).setConnectTimeout(100)
                .setSocketTimeout(600).setRedirectsEnabled(false).build();
        http=HttpClients.custom().disableAutomaticRetries().disableCookieManagement().disableRedirectHandling()
                .disableContentCompression().setMaxConnTotal(1).setMaxConnPerRoute(1).setDefaultRequestConfig(limits).build();
    }

    @Override public Call prepare(List<Map<String,String>> messages) throws IOException {
        if (closed.get() || messages==null || messages.size()!=1 || messages.get(0)==null
                || !"user".equals(messages.get(0).get("role"))) throw new IOException("判轮只接收单段转写");
        String text=messages.get(0).get("content");
        if (text==null || text.isBlank() || text.length()>128 || text.contains("<|") || text.contains("|>")
                || text.chars().anyMatch(Character::isISOControl)) throw new IOException("转写窗口不适用");
        // 与上游空 system + user + add_generation_prompt 对齐，不能省掉第一行而让模型补默认身份。
        String prompt="<|im_start|>system\n<|im_end|>\n<|im_start|>user\n"+text+"<|im_end|>\n<|im_start|>assistant\n";
        var body=json.createObjectNode().put("prompt",prompt).put("n_predict",1).put("temperature",0)
                .put("cache_prompt",true).put("stream",false);
        return new Request(json.writeValueAsBytes(body));
    }

    String decode(byte[] data) throws IOException {
        var node=json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(data);
        if (node==null || !node.isObject() || node.hasNonNull("error")
                || !"ten-turn-q4".equals(node.path("model").asText())
                || !node.path("tokens_predicted").isIntegralNumber() || !node.path("tokens_predicted").canConvertToInt()
                || node.path("tokens_predicted").intValue()!=1
                || !node.path("truncated").isBoolean() || node.path("truncated").booleanValue()
                || !node.path("content").isTextual()
                || !LABELS.contains(node.path("content").textValue())) throw new IOException("判轮响应无效");
        return node.path("content").textValue();
    }

    private final class Request implements Call {
        private final HttpPost post=new HttpPost(endpoint);
        private final AtomicBoolean once=new AtomicBoolean();
        private volatile boolean sent;

        Request(byte[] data) {
            post.setHeader("Authorization","Bearer "+key);
            post.setEntity(new ByteArrayEntity(data,ContentType.APPLICATION_JSON));
        }

        @Override public long inputBound() { return 512; }
        @Override public boolean mayHaveSent() { return sent; }
        @Override public Tokens tokens() { return null; }
        @Override public void cancel() { post.abort(); }

        @Override public Finish execute(Consumer<String> receiver) throws IOException {
            if (!once.compareAndSet(false,true) || !active.compareAndSet(null,this))
                throw new IOException("判轮请求已使用或服务忙");
            try {
                if (closed.get() || post.isAborted()) throw new InterruptedIOException();
                sent=true;
                try (var response=http.execute(post)) {
                    var entity=response.getEntity();
                    if (response.getStatusLine().getStatusCode()!=200 || entity==null || entity.getContentLength()>32768)
                        throw new IOException("本机判轮暂不可用");
                    byte[] data=entity.getContent().readNBytes(32769);
                    if (data.length>32768) throw new IOException("判轮响应过长");
                    String label=decode(data);
                    if (closed.get() || post.isAborted()) throw new InterruptedIOException();
                    receiver.accept(label);
                    return Finish.LENGTH;
                }
            } finally {
                active.compareAndSet(this,null);
            }
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false,true)) return;
        var request=active.get();
        if (request!=null) request.cancel();
        try { http.close(); } catch (IOException ignored) { /* 仅释放可选服务连接 */ }
    }
}
