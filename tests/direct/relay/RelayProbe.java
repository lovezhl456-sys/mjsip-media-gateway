package lab;

import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.sip.relay.RelayClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.locks.LockSupport;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

/** 只生成测试音，不读取或使用宿主机麦克风，排队和连接均经过真实的接入实现。 */
public final class RelayProbe implements SpeechBackend.Output {
    private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
    private final DataOutputStream frames=new DataOutputStream(bytes);
    private final long started=System.nanoTime();
    @Override public synchronized void play(long epoch,byte[] pcm,int rate) {
        if (epoch!=1 || rate!=8000 || pcm.length!=320) throw new AssertionError("Unexpected media");
        try {
            frames.writeLong((System.nanoTime()-started)/1000);
            frames.write(pcm);
        } catch(IOException unexpected) { throw new UncheckedIOException(unexpected); }
    }
    @Override public void transcript(long generation,String text) {}
    @Override public long interrupt(String reason) { throw new AssertionError(reason); }

    private void run(char mode) throws Exception {
        var client=new RelayClient(Path.of("/node"));
        var id="probe-"+"a".repeat(32);
        String role=(mode=='p'?"p-":"s-")+(mode=='x'?"c":"b").repeat(32);
        long next=System.nanoTime();
        int step=0,remaining=0,trigger=0;
        boolean paused=false;
        byte[] silence=new byte[320];
        var tone=ByteBuffer.allocate(320).order(ByteOrder.LITTLE_ENDIAN);
        for (int i=0;i<160;i++) tone.putShort((short)(14000*Math.sin(2*Math.PI*i*450/8000)));
        SpeechStatus.State before=null;
        try (var leg=client.open(id,role,this)) {
            long end=System.nanoTime()+145_000_000_000L;
            while (System.nanoTime()<end) {
                var status=leg.status().state();
                if (status!=before) {
                    before=status;
                    System.out.println("PROBE "+status);
                    if (status==SpeechStatus.State.READY) {
                        if (mode=='x') throw new AssertionError("Wrong ticket");
                        Files.writeString(Path.of("/tmp/ready"),"1");
                    }
                    if (status==SpeechStatus.State.UNAVAILABLE) break;
                }
                if (step++%4==0) {
                    if (Files.isRegularFile(Path.of("/tmp/end"))) break;
                    boolean stopInput=Files.isRegularFile(Path.of("/tmp/pause")) && !Files.isRegularFile(Path.of("/tmp/continue"));
                    if (stopInput!=paused) {
                        paused=stopInput;
                        System.out.println(paused ? "MEDIA_PAUSED" : "MEDIA_RESUMED");
                    }
                    if (Files.isRegularFile(Path.of("/tmp/trigger-"+(trigger+1)))) {
                        trigger++;
                        remaining=20;
                        System.out.println("INPUT "+trigger);
                    }
                    if (Files.deleteIfExists(Path.of("/tmp/snapshot"))) dump();
                }
                long now=System.nanoTime();
                if (!paused && status==SpeechStatus.State.READY) {
                    var pcm=remaining>0?tone.array():silence;
                    if (remaining>0) remaining--;
                    leg.accept(1,new PcmPacket(pcm,8000,now));
                }
                next=Math.max(next+20_000_000L,now);
                LockSupport.parkNanos(next-System.nanoTime());
            }
        }
        dump();
        System.out.println("PROBE_DONE");
    }
    private synchronized void dump() throws IOException {
        Files.write(Path.of("/tmp/received"),bytes.toByteArray());
        Files.writeString(Path.of("/tmp/saved"),Integer.toString(bytes.size()));
    }
    public static void main(String[] args) throws Exception { new RelayProbe().run(args[0].charAt(0)); }
}
