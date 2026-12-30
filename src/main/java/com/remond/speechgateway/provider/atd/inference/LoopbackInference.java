package com.remond.speechgateway.provider.atd.inference;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;

/** 仅连接回环推理端点，绝不向重定向地址发送用户音频。 */
public final class LoopbackInference implements AcousticInference {
    private final String base, health;
    private final ObjectMapper json;
    private final CloseableHttpClient http;

    public LoopbackInference(int port, ObjectMapper json) { this(port,json,false); }

    public LoopbackInference(int port, ObjectMapper json, boolean gateway) {
        if (port<1024 || port>65535) throw new IllegalArgumentException("推理端口无效");
        String host="http://127.0.0.1:"+port;
        base=host+(gateway ? "/v1/voice/mjsip." : "/v1/");
        health=gateway ? base+"asr/health" : host+"/health";
        this.json=json;
        http=HttpClients.custom().disableCookieManagement().disableAutomaticRetries()
                .disableRedirectHandling().disableContentCompression().setMaxConnPerRoute(2)
                .setMaxConnTotal(2).build();
    }

    @Override public void check() throws IOException {
        var status = json.readTree(fetch(new HttpGet(health),"application/json",4096,2000));
        if (!"atd-inference/1".equals(status.path("protocol").asText()) || !status.path("ok").asBoolean()
                || status.path("input_hz").asInt()!=16000 || status.path("output_hz").asInt()!=24000) {
            throw new IOException("语音推理协议不匹配");
        }
    }

    @Override public String recognize(byte[] pcm, boolean brief) throws IOException {
        if (pcm.length==0) return "";
        if (pcm.length>90*32000 || pcm.length%640!=0) throw new IOException("识别窗口长度不合法");
        HttpPost post = new HttpPost(base+(brief ? "short-asr" : "asr"));
        post.setEntity(new ByteArrayEntity(pcm,ContentType.APPLICATION_OCTET_STREAM));
        var text=json.readTree(fetch(post,"application/json",16384,brief ? 2000 : 10000)).path("text");
        if (!text.isTextual() || text.textValue().length()>1800) throw new IOException("无法解析转写");
        return text.textValue().strip();
    }

    @Override public byte[] synthesize(String text, String lang, double speed) throws IOException {
        HttpPost post=new HttpPost(base+"tts");
        post.setEntity(new ByteArrayEntity(json.writeValueAsBytes(Map.of("text",text,"lang",lang,"speed",speed)),
                ContentType.APPLICATION_JSON));
        byte[] pcm=fetch(post,"application/octet-stream",36*48000,15000);
        if (pcm.length==0 || (pcm.length&1)!=0) throw new IOException("无效的合成音频");
        return pcm;
    }

    private byte[] fetch(HttpRequestBase request, String type, int max, int timeout) throws IOException {
        request.setConfig(RequestConfig.custom().setConnectTimeout(1200).setConnectionRequestTimeout(1200)
                .setSocketTimeout(timeout).setRedirectsEnabled(false).build());
        Runnable abort = request::abort;
        Cancellation owner = Cancellation.attach(abort);
        try (var response=http.execute(request)) {
            var body=response.getEntity();
            if (response.getStatusLine().getStatusCode()!=200 || body==null || body.getContentType()==null
                    || !type.equalsIgnoreCase(body.getContentType().getValue().split(";",2)[0].strip())
                    || body.getContentLength()>max) throw new IOException("语音推理接口返回异常");
            byte[] bytes=body.getContent().readNBytes(max+1);
            if (bytes.length>max) throw new IOException("本地模型响应超限");
            return bytes;
        } finally {
            if (owner != null) owner.detach(abort);
        }
    }

    @Override public void close() {
        try { http.close(); } catch (IOException ignored) { /* 通话已经结束。 */ }
    }
}
