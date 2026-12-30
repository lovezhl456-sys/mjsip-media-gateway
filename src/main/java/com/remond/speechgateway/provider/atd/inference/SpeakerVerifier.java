package com.remond.speechgateway.provider.atd.inference;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** 仅发到固定回环地址。每个请求自包含，服务不持有通话身份或历史。 */
@FunctionalInterface
public interface SpeakerVerifier {
    CompletableFuture<Double> compare(byte[] reference,byte[] current);

    static SpeakerVerifier local(int port) {
        if (port<1024 || port>65535) throw new IllegalArgumentException("声纹服务端口无效");
        URI endpoint=URI.create("http://127.0.0.1:"+port+"/v1/speaker");
        var client=Local.CLIENT;
        return (ref,clip)-> {
            var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(350))
                    .header("Content-Type","application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.concat(
                            HttpRequest.BodyPublishers.ofByteArray(ByteBuffer.allocate(4).putInt(ref.length).array()),
                            HttpRequest.BodyPublishers.ofByteArray(ref),HttpRequest.BodyPublishers.ofByteArray(clip)))
                    .build();
            var response=client.sendAsync(request,HttpResponse.BodyHandlers.ofByteArray());
            var score=response.thenApply(r->{
                if (r.statusCode()!=200 || r.body().length!=4) return Double.NaN;
                return (double)ByteBuffer.wrap(r.body()).getFloat();
            });
            score.whenComplete((value,error)->{ if (score.isCancelled()) response.cancel(true); });
            return score;
        };
    }

    final class Local {
        private Local() {}
        private static final HttpClient CLIENT=HttpClient.newBuilder().proxy(ProxySelector.of(null))
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(150)).build();
    }
}
