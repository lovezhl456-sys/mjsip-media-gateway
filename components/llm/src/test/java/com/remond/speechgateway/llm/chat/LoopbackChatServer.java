package com.remond.speechgateway.llm.chat;

import com.remond.speechgateway.llm.LanguageModel;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 用同一条回环 TCP 连接观察预连接、正式请求和第二次复用。没有 HTTP 代理或外部服务。 */
final class LoopbackChatServer implements AutoCloseable {
    record Request(String firstLine, Map<String,String> headers, byte[] body) {}

    private final ServerSocket listener;
    private final ExecutorService client = Executors.newSingleThreadExecutor();

    LoopbackChatServer() throws IOException {
        listener=new ServerSocket(0,3,InetAddress.getByName("127.0.0.1"));
        listener.setSoTimeout(3000);
    }

    URI endpoint() {
        return URI.create("http://127.0.0.1:"+listener.getLocalPort()+"/models/chat");
    }

    Future<LanguageModel.Finish> execute(LanguageModel.Call call, Consumer<String> sink) {
        return client.submit(()->call.execute(sink));
    }

    Socket accept() throws IOException {
        Socket socket=listener.accept();
        socket.setSoTimeout(3000);
        return socket;
    }

    boolean hasAdditionalConnection() throws IOException {
        listener.setSoTimeout(120);
        try (var unexpected=listener.accept()) {
            return unexpected.isConnected();
        } catch (SocketTimeoutException none) {
            return false;
        } finally {
            listener.setSoTimeout(3000);
        }
    }

    static Request read(Socket socket) throws IOException {
        var stream=socket.getInputStream();
        var bytes=new ByteArrayOutputStream();
        int tail=0;
        while (tail!=0x0D0A0D0A) {
            int b=stream.read();
            if (b<0) throw new EOFException("未收全请求头");
            if (bytes.size()>16384) throw new IOException("测试请求头超出上限");
            bytes.write(b);
            tail=tail<<8 | b;
        }
        String[] lines=bytes.toString(StandardCharsets.US_ASCII).split("\r\n");
        var headers=new TreeMap<String,String>();
        for (int i=1;i<lines.length;i++) {
            int colon=lines[i].indexOf(':');
            if (colon<=0) throw new IOException("测试请求头无效");
            headers.put(lines[i].substring(0,colon).toLowerCase(Locale.ROOT),lines[i].substring(colon+1).strip());
        }
        int length=Integer.parseInt(headers.getOrDefault("content-length","-1"));
        if (length<0 || length>131072) throw new IOException("测试请求长度无效");
        byte[] body=stream.readNBytes(length);
        if (body.length!=length) throw new EOFException("未收全请求正文");
        return new Request(lines[0],headers,body);
    }

    static void send(Socket socket,String body) throws IOException {
        respond(socket,200,"text/event-stream; charset=utf-8",body);
    }

    static void respond(Socket socket,int status,String type,String body) throws IOException {
        byte[] data=body.getBytes(StandardCharsets.UTF_8);
        String location=status==307 ? "Location: /redirect\r\n" : "";
        String headers="HTTP/1.1 "+status+" Response\r\n"+location
                +"Content-Type: "+type+"\r\nContent-Length: "+data.length+"\r\nConnection: keep-alive\r\n\r\n";
        completeResponse(socket, headers, body);
    }

    // 客户端可以在看到不匹配的响应头时立即关闭。完整响应一次写出，避免第二次写与预期关闭竞速。
    static void completeResponse(Socket socket, String headers, String body) throws IOException {
        var out = socket.getOutputStream();
        out.write((headers + body).getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    static void startStream(Socket socket) throws IOException {
        var out=socket.getOutputStream();
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                +"Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    static void chunk(Socket socket,byte[] bytes) throws IOException {
        var out=socket.getOutputStream();
        out.write((Integer.toHexString(bytes.length)+"\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.write('\r');
        out.write('\n');
        out.flush();
    }

    @Override public void close() throws IOException {
        try {
            listener.close();
        } finally {
            client.shutdownNow();
            try {
                if (!client.awaitTermination(3,TimeUnit.SECONDS)) throw new IOException("文字模型测试线程未结束");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("回环测试退出被中断",e);
            }
        }
    }
}
