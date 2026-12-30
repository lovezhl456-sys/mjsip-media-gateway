package com.remond.speechgateway.llm.chat;

import java.io.IOException;
import java.net.URI;
import org.apache.http.HttpClientConnection;
import org.apache.http.HttpHost;
import org.apache.http.HttpHeaders;
import org.apache.http.conn.routing.HttpRoute;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.message.BasicHttpRequest;
import org.apache.http.protocol.HttpContext;

/** 可选本机 HTTP 代理。隧道握手只指定目标主机，鉴权及正文始终在校验过的 TLS 中发送。 */
final class ConnectionRoute {
    private ConnectionRoute() {}

    static HttpRoute of(URI endpoint,int proxyPort) {
        boolean secure="https".equals(endpoint.getScheme());
        int port=endpoint.getPort()<0 ? (secure ? 443 : 80) : endpoint.getPort();
        HttpHost host=new HttpHost(endpoint.getHost(),port,endpoint.getScheme());
        if (proxyPort==0) return new HttpRoute(host,null,secure);
        if (proxyPort<1024 || proxyPort>65535 || !secure || port!=443
                || !"api.openai.com".equalsIgnoreCase(host.getHostName()))
            throw new IllegalArgumentException("此接口不允许使用本机代理");
        return new HttpRoute(host,null,new HttpHost("127.0.0.1",proxyPort,"http"),true);
    }

    static void connect(PoolingHttpClientConnectionManager pool, HttpClientConnection connection,
                        HttpRoute route, HttpContext context, int timeout) throws IOException {
        pool.connect(connection,route,timeout,context);
        connection.setSocketTimeout(timeout);
        if (route.isTunnelled()) {
            String host=route.getTargetHost().toHostString();
            var connect=new BasicHttpRequest("CONNECT",host);
            connect.setHeader(HttpHeaders.HOST,host);
            try {
                connection.sendRequestHeader(connect);
                connection.flush();
                var response=connection.receiveResponseHeader();
                if (response.getStatusLine().getStatusCode()!=200) throw new IOException("本机代理无法建立安全连接");
            } catch (org.apache.http.HttpException malformed) {
                throw new IOException("本机代理隧道响应无效");
            }
            pool.upgrade(connection,route,context);
        }
        // 仅绑定输入流，供下次租用前的存活检查使用。
        connection.flush();
        pool.routeComplete(connection,route,context);
    }
}
