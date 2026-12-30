package com.remond.speechgateway.llm.phrase;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;

/** Qwen2.5-0.5B 单槽推理。端口、协议、模型名均固定，不复用外部 GPT 的通道与凭据。 */
public final class LocalPhraseSelector implements PhraseSelector {
    private static final String ALIAS="phone-ack-05b";
    private static final String URL="http://127.0.0.1:19382/completion";
    private final ObjectMapper json;
    private final String localKey;
    private final CloseableHttpClient http;
    private final AtomicReference<HttpPost> active=new AtomicReference<>();

    public LocalPhraseSelector(ObjectMapper json,String localKey) {
        if (localKey==null || !localKey.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("本地短语通道无效");
        this.localKey=localKey;
        this.json=json;
        var limits=RequestConfig.custom().setConnectTimeout(80).setConnectionRequestTimeout(40)
                .setSocketTimeout(420).setRedirectsEnabled(false).build();
        http=HttpClients.custom().disableAutomaticRetries().disableCookieManagement().disableRedirectHandling()
                .disableContentCompression().setMaxConnTotal(1).setMaxConnPerRoute(1).setDefaultRequestConfig(limits).build();
    }

    @Override public Optional<String> select(String text,List<String> choices) throws IOException {
        if (text==null || text.isBlank() || text.length()>96 || text.contains("<|") || text.contains("|>")
                || choices.isEmpty() || choices.size()>5 || choices.stream().anyMatch(s->!s.matches("[\\p{IsHan}]{1,6}。")))
            return Optional.empty();
        String prompt="<|im_start|>system\n选择一句过渡语。一般问题说“我想想。”，多个条件或步骤说“我理一下。”，需要等待说“稍等。”，寒暄、拒绝、含糊或不宜插话说“无”。禁止回答问题。<|im_end|>\n<|im_start|>user\n"
                +text+"<|im_end|>\n<|im_start|>assistant\n";
        String grammar="root ::= \""+String.join("\" | \"",choices)+"\" | \"无\"";
        var body=json.createObjectNode().put("prompt",prompt).put("grammar",grammar)
                .put("n_predict",9).put("temperature",0).put("cache_prompt",true).put("stream",false);
        var post=new HttpPost(URL);
        post.setHeader("Authorization","Bearer "+localKey);
        post.setEntity(new ByteArrayEntity(json.writeValueAsBytes(body),ContentType.APPLICATION_JSON));
        if (!active.compareAndSet(null,post)) return Optional.empty();
        try (var response=http.execute(post)) {
            var entity=response.getEntity();
            if (response.getStatusLine().getStatusCode()!=200 || entity==null || entity.getContentLength()>32768)
                return Optional.empty();
            byte[] data=entity.getContent().readNBytes(32769);
            if (data.length>32768) return Optional.empty();
            return decode(data,choices);
        } finally {
            active.compareAndSet(post,null);
        }
    }

    Optional<String> decode(byte[] data,List<String> choices) throws IOException {
        var response=json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(data);
        if (response==null || !response.isObject() || response.hasNonNull("error")
                || !ALIAS.equals(response.path("model").asText()) || !"eos".equals(response.path("stop_type").asText())
                || !response.path("content").isTextual()) return Optional.empty();
        String result=response.path("content").textValue();
        return choices.contains(result) ? Optional.of(result) : Optional.empty();
    }

    @Override public void cancel() {
        var request=active.get();
        if (request!=null) request.abort();
    }
    @Override public void close() {
        cancel();
        try { http.close(); } catch (IOException ignored) { /* 关闭不影响正式回答 */ }
    }
}
