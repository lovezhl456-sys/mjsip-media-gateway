package com.remond.speechgateway.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;

/** 私有目录、同目录暂存、完整落盘后原子替换，不因损坏或写入失败而退回空目录。 */
public final class JsonFiles {
    private final ObjectMapper json;

    public JsonFiles(ObjectMapper json) { this.json = json; }

    public static Path directory(Path dir) throws IOException {
        if (!dir.isAbsolute() || Files.isSymbolicLink(dir)) throw new IOException("需要独立的绝对目录");
        if (!Files.isDirectory(dir)) Files.createDirectories(dir,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        return dir;
    }

    public <T> T read(Path file, Class<T> type) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file) || Files.size(file) > 32L * 1024 * 1024)
            throw new IOException("私有存储文件无效或超出上限");
        return json.readValue(Files.readAllBytes(file), type);
    }

    public void write(Path file, Object state) throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("不写入链接");
        byte[] data = json.writeValueAsBytes(state);
        if (data.length > 32 * 1024 * 1024) throw new IOException("私有存储已达上限");
        Path temp = Files.createTempFile(file.getParent(), ".write-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                var bytes = ByteBuffer.wrap(data);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
