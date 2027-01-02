import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.media.dsp.NativeCodec;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.restcomm.media.core.spi.memory.Memory;

/** FFmpeg 的 G.729 通常只有解码器。用待验包提取的编码器产生逐帧输入，再交给独立解码器验收。 */
class SendG729 {
    public static void main(String[] args) throws Exception {
        try (var codec = new NativeCodec(CodecProfile.of(Codec.G729, 18, "annexb=no"));
             var out = new DataOutputStream(Files.newOutputStream(Path.of(args[0])))) {
            var frame = Memory.allocate(320);
            try {
                frame.setOffset(0);
                frame.setLength(320);
                frame.setPlaybackGeneration(1);
                var pcm = ByteBuffer.wrap(frame.getData()).order(ByteOrder.LITTLE_ENDIAN);
                for (int k=0; k<100; k++) {
                    pcm.clear();
                    for (int i=0;i<160;i++) {
                        double t=(k*160+i)/8000.0;
                        pcm.putShort((short)(9000*Math.sin(2*Math.PI*650*t)));
                    }
                    byte[] data=codec.encode(frame,0);
                    if (data==null || data.length!=20) throw new AssertionError("G.729 编码长度错误");
                    out.write(data);
                }
            } finally { frame.recycle(); }
        }
    }
}
