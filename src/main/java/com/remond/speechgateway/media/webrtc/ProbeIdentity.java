package com.remond.speechgateway.media.webrtc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

/** 仅对合成音自检生成一次临时 DTLS 身份。文件不进站点、通话记录或发布目录。 */
public final class ProbeIdentity implements AutoCloseable {
    private final Path root;

    private ProbeIdentity(Path root) {this.root=root;}

    public static ProbeIdentity create() throws IOException {
        var folder=Files.createTempDirectory("voice-rtc-",PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        var id=new ProbeIdentity(folder);
        try {
            // 系统 LibreSSL 默认可能写显式 EC 参数，浏览器会在 ICE 连通后拒绝 DTLS 证书。
            id.run("openssl","genpkey","-algorithm","EC","-pkeyopt","ec_paramgen_curve:prime256v1",
                    "-pkeyopt","ec_param_enc:named_curve","-out","key.pem");
            id.run("openssl","req","-new","-x509","-key","key.pem","-sha256","-days","1",
                    "-subj","/CN=127.0.0.1","-out","cert.pem");
            return id;
        } catch(IOException | RuntimeException failure) {
            id.close();
            throw failure;
        }
    }

    private void run(String... command) throws IOException {
        var builder=new ProcessBuilder(command).directory(root.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().keySet().retainAll(java.util.Set.of("PATH","LANG","TMPDIR","LC_ALL"));
        var process=builder.start();
        try {
            if(!process.waitFor(2,TimeUnit.SECONDS) || process.exitValue()!=0)
                throw new IOException("无法创建本次自检证书");
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("自检准备中断");
        } finally {
            if(process.isAlive()) process.destroyForcibly();
        }
    }

    public String key() {return root.resolve("key.pem").toString();}
    public String certificate() {return root.resolve("cert.pem").toString();}

    @Override public void close() throws IOException {
        try {Files.deleteIfExists(Path.of(key()));}
        finally {
            try {Files.deleteIfExists(Path.of(certificate()));}
            finally {Files.deleteIfExists(root);}
        }
    }
}
