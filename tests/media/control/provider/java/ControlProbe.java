package fixture;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.SpeechBackendProvider;
import java.util.Map;
import org.springframework.boot.autoconfigure.AutoConfiguration;

/** 只装入临时网关。观察路径和控制路径分别注入故障，通话本身保持回声。 */
@AutoConfiguration
public class ControlProbe implements SpeechBackendProvider {
    @Override public String id() { return "control-probe"; }
    @Override public Binding bind(Route route) { return call -> new Probe(call.output()); }

    private static final class Probe implements SpeechBackend {
        private final Output output;
        private boolean failed;

        Probe(Output output) { this.output = output; }

        @Override public boolean usesTelephonePcm() { return true; }
        @Override public void accept(long generation, PcmPacket packet) {
            output.play(generation, packet.pcm16le(), packet.sampleRate());
        }
        @Override public void interrupt(long generation) {}
        @Override public void close() {}

        @Override public Map<String, Long> acousticMetrics() {
            String mode = System.getProperty("fixture.metrics", "normal");
            if (mode.equals("fail")) throw new IllegalStateException("fixture metrics");
            if (mode.equals("slow")) {
                try { Thread.sleep(550); }
                catch (InterruptedException stopping) { Thread.currentThread().interrupt(); }
            }
            return Map.of("synthetic", 1L);
        }

        private void failOnce(String step) {
            if (failed || !step.equals(System.getProperty("fixture.callback"))) return;
            failed = true;
            if (Boolean.getBoolean("fixture.state")) throw new IllegalStateException("fixture control");
            throw new RuntimeException("fixture control");
        }

        @Override public void controlSuspended() { failOnce("suspend"); }
        @Override public void resumedAfterHold() { failOnce("resume"); }
    }
}
