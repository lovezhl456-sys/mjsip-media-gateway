package example.echo;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.SpeechBackendProvider;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.AutoConfiguration;

/** 由示例 JAR 自己声明的 Bean，不需要网关扫描示例包。 */
@AutoConfiguration
public class EchoProvider implements SpeechBackendProvider {
    @Override public String id() { return "demo-echo"; }

    @Override public Binding bind(Route route) {
        if (!route.options().equals(Map.of("profile", "echo"))) {
            throw new IllegalArgumentException("demo-echo 只接受 options.profile=echo");
        }
        return call -> new EchoCall(call.output());
    }

    private static final class EchoCall implements SpeechBackend {
        private final Output output;
        private final AtomicInteger frames = new AtomicInteger();
        private final AtomicInteger interrupts = new AtomicInteger();

        EchoCall(Output output) { this.output = output; }

        @Override public boolean usesTelephonePcm() { return true; }

        @Override public void accept(long generation, PcmPacket packet) {
            frames.incrementAndGet();
            output.play(generation, packet.pcm16le(), packet.sampleRate());
        }

        @Override public void interrupt(long generation) {
            // 没有缓存或异步请求。真实实现必须取消先前代次的排队工作。
            interrupts.incrementAndGet();
        }

        @Override public void close() {
            System.getLogger(EchoProvider.class.getName()).log(System.Logger.Level.INFO,
                    "demo-echo closed frames=" + frames.get() + " interrupts=" + interrupts.get());
        }
    }
}
