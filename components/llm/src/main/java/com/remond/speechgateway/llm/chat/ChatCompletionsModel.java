package com.remond.speechgateway.llm.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.LanguageModel;
import com.remond.speechgateway.llm.ModelHttpException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.http.HttpConnection;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.conn.ManagedHttpClientConnection;
import org.apache.http.conn.routing.HttpRoute;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;

/** Chat Completions 兼容的文本模型组件。每个实例持有独立的连接和凭据。 */
public final class ChatCompletionsModel implements LanguageModel {
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();
    private static ScheduledThreadPoolExecutor deadlines() {
        var pool = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "llm-deadline");
            thread.setDaemon(true);
            return thread;
        });
        pool.setRemoveOnCancelPolicy(true);
        return pool;
    }

    private final URI endpoint;
    private final GatewayBinding binding;
    private final String model, key;
    private final int timeout, outputLimit;
    private final boolean disableThinking;
    private final ObjectMapper json;
    private final PoolingHttpClientConnectionManager pool = new PoolingHttpClientConnectionManager();
    private final CloseableHttpClient http;
    private final HttpRoute route;
    private volatile boolean timing;
    private volatile Socket previous;
    private volatile boolean previousMissing;

    public ChatCompletionsModel(URI endpoint, String model, String key, int timeoutMs, int outputLimit,
                                boolean disableThinking, ObjectMapper json) {
        this(endpoint,model,key,timeoutMs,outputLimit,disableThinking,json,0);
    }

    public ChatCompletionsModel(URI endpoint, String model, String key, int timeoutMs, int outputLimit,
                                boolean disableThinking, ObjectMapper json, int proxyPort) {
        this(endpoint,model,key,timeoutMs,outputLimit,disableThinking,json,proxyPort,null);
    }

    public static ChatCompletionsModel gateway(URI endpoint,String workflow,String provider,String model,
                    int timeoutMs,int outputLimit,boolean disableThinking,ObjectMapper json) {
        var binding=new GatewayBinding(workflow,provider);
        binding.check(endpoint,model);
        return new ChatCompletionsModel(endpoint,model,"",timeoutMs,outputLimit,disableThinking,json,0,binding);
    }

    private ChatCompletionsModel(URI endpoint, String model, String key, int timeoutMs, int outputLimit,
                                boolean disableThinking, ObjectMapper json, int proxyPort, GatewayBinding binding) {
        this.binding=binding;
        boolean secure = "https".equals(endpoint.getScheme());
        if (endpoint.getHost()==null || endpoint.getRawUserInfo()!=null || endpoint.getRawQuery()!=null
                || endpoint.getFragment()!=null || timeoutMs<=0 || outputLimit<=0
                || (!secure && !("http".equals(endpoint.getScheme()) && key.isEmpty()
                    && ("127.0.0.1".equals(endpoint.getHost()) || "[::1]".equals(endpoint.getHost())))))
            throw new IllegalArgumentException("文字模型地址或请求参数无效");
        this.endpoint = endpoint;
        this.model = Objects.requireNonNull(model);
        this.key = Objects.requireNonNull(key);
        this.json = json;
        this.timeout = timeoutMs;
        this.outputLimit = outputLimit;
        this.disableThinking = disableThinking;
        route = ConnectionRoute.of(endpoint,proxyPort);
        pool.setMaxTotal(1);
        pool.setDefaultMaxPerRoute(1);
        // 发送正文前先识别已被对端关闭的预连接。请求发送之后一律不自动重试。
        pool.setValidateAfterInactivity(1);
        var request = RequestConfig.custom().setProxy(route.getProxyHost()).setConnectTimeout(Math.min(3500,timeout))
                .setConnectionRequestTimeout(Math.min(2500,timeout)).setSocketTimeout(timeout)
                .setRedirectsEnabled(false).setContentCompressionEnabled(false).build();
        http = HttpClients.custom().setConnectionManager(pool).disableAutomaticRetries()
                .disableRedirectHandling().disableCookieManagement().disableAuthCaching()
                .disableConnectionState().disableContentCompression().setDefaultRequestConfig(request).build();
    }

    @Override public void enableTiming() { timing=true; }

    // 每个模型实例只有一条池连接。只在当前租约内比较实际 TCP/TLS 对象，连接编号与预热次数都不作证据。
    private Boolean observe(HttpConnection connection) {
        Socket current=null;
        try {
            if (connection instanceof ManagedHttpClientConnection managed) current=managed.getSocket();
        } catch (RuntimeException detached) {
            // 取消或无响应体可能提前归还连接，观测缺失不能改变模型请求结果。
        }
        // 首次创建时连接池为空。若上一租约已失去证据，本次只重建比较基准。
        boolean unknown=previousMissing || current==null;
        previousMissing=current==null;
        Socket prior=previous;
        previous=current;
        return unknown ? null : current==prior;
    }

    @Override public void warm() throws IOException {
        // 只建立 TCP/TLS，不通过伪造的模型请求探活。正式请求租用同一个连接池。
        var context = HttpClientContext.create();
        try {
            var connection = pool.requestConnection(route,null).get(120, TimeUnit.MILLISECONDS);
            boolean ready = false;
            try {
                if (!connection.isOpen()) {
                    ConnectionRoute.connect(pool,connection,route,context,Math.min(1500,timeout));
                }
                if (timing) observe(connection);
                ready = true;
            } finally {
                if (!ready) connection.shutdown();
                pool.releaseConnection(connection,null,2500,TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("预连接已中止");
        } catch (ExecutionException e) {
            throw new IOException("预连接不可用");
        }
    }

    @Override public Call prepare(List<Map<String,String>> messages) throws IOException {
        byte[] body=binding==null ? ChatRequest.encode(json,endpoint,model,outputLimit,disableThinking,messages)
                : ChatRequest.encode(json,"openai".equals(binding.provider()),binding.workflow(),outputLimit,disableThinking,messages);
        var post = new HttpPost(endpoint);
        post.setEntity(new ByteArrayEntity(body,ContentType.APPLICATION_JSON));
        post.setHeader("Accept","text/event-stream");
        if (binding!=null) binding.bind(post,model);
        if (!key.isEmpty()) post.setHeader("Authorization","Bearer "+key);
        return new StreamingCall(post,body.length+64L+messages.size()*16L);
    }

    private final class StreamingCall implements Call {
        private final HttpPost post;
        private final long inputBound;
        private final AtomicBoolean used = new AtomicBoolean();
        private final ChatStream decoder = new ChatStream(json,model);
        private volatile boolean sending;
        private volatile Tokens accepted;
        private volatile TransportTiming transport;

        StreamingCall(HttpPost post, long inputBound) {
            this.post = post;
            this.inputBound = inputBound;
        }

        @Override public long inputBound() { return inputBound; }
        @Override public boolean mayHaveSent() { return sending; }
        @Override public Tokens tokens() { return accepted; }
        @Override public TransportTiming transportTiming() { return transport; }
        @Override public void cancel() { post.abort(); }

        @Override public Finish execute(Consumer<String> delta) throws IOException {
            if (!used.compareAndSet(false,true) || post.isAborted()) throw new InterruptedIOException("请求已撤回");
            var expiry = DEADLINES.schedule(post::abort,timeout,TimeUnit.MILLISECONDS);
            try {
                if (post.isAborted()) throw new InterruptedIOException("请求已撤回");
                var context=timing ? HttpClientContext.create() : null;
                sending = true;
                if (context!=null) transport=new TransportTiming(System.nanoTime(),null);
                try (var response = context==null ? http.execute(post) : http.execute(post,context)) {
                    if (context!=null) transport=new TransportTiming(transport.submittedNanos(),observe(context.getConnection()));
                    var entity = response.getEntity();
                    int status=response.getStatusLine().getStatusCode();
                    if (status!=200) {
                        post.abort();
                        throw new ModelHttpException(status);
                    }
                    if (binding!=null) {
                        try {
                            Boolean upstream=binding.verify(response,model);
                            if (context!=null) transport=new TransportTiming(transport.submittedNanos(),transport.reused(),upstream);
                        } catch (IOException mismatch) {
                            post.abort();
                            throw mismatch;
                        }
                    }
                    if (entity==null ||
                            entity.getContentType()==null || !entity.getContentType().getValue()
                                .split(";",2)[0].strip().equalsIgnoreCase("text/event-stream")) {
                        post.abort();
                        throw new IOException("文字模型未提供有效事件流");
                    }
                    try {
                        var finish=decoder.read(entity.getContent(),delta,post::isAborted);
                        // 读完 SSE 结束标记后的 HTTP 尾部，让下次追问能复用同一条连接。
                        org.apache.http.util.EntityUtils.consume(entity);
                        if (post.isAborted()) throw new InterruptedIOException("请求已撤回");
                        accepted=decoder.tokens();
                        return finish;
                    } catch (IOException | RuntimeException ex) {
                        post.abort();
                        throw ex;
                    }
                }
            } finally {
                expiry.cancel(false);
            }
        }
    }

    @Override public void close() {
        previous=null;
        try { http.close(); } catch (IOException ignored) { pool.shutdown(); }
    }
}
