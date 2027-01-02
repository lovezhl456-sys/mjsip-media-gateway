package com.remond.speechgateway.media.dsp;

import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.slf4j.LoggerFactory;

/** 只加载随已验证制品发布的本机 DSP，路径不受请求参数影响。 */
public final class NativeMedia {
    private NativeMedia() {}
    private static final class State {
        private static final boolean READY = load();
    }
    public static boolean available() {return State.READY;}
    public static boolean extended() {return Boolean.getBoolean("mjsip.media.codecs") && available();}

    private static boolean load() {
        if (ByteOrder.nativeOrder()!=ByteOrder.LITTLE_ENDIAN) return false;
        String name=System.mapLibraryName("mjsip_media");
        String path="/native-media/"+name;
        try (var body=NativeMedia.class.getResourceAsStream(path);
             var check=NativeMedia.class.getResourceAsStream(path+".sha256")) {
            if (body==null || check==null) return false;
            byte[] bytes=body.readAllBytes();
            String expected=new String(check.readAllBytes(), StandardCharsets.US_ASCII).strip();
            String actual=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!actual.equals(expected)) throw new IOException("媒体库摘要不符");
            Path scratch=Files.createTempDirectory("mjsip-media-");
            Path file=scratch.resolve(name);
            try {
                Files.write(file,bytes);
                System.load(file.toString());
                return true;
            } finally {
                Files.deleteIfExists(file);
                Files.deleteIfExists(scratch);
            }
        } catch (Exception | LinkageError failure) {
            LoggerFactory.getLogger(NativeMedia.class).warn("原生媒体扩展未加载，保留基础电话能力 ({})",
                    failure.getClass().getSimpleName());
            return false;
        }
    }
}
