package framework;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** One backend process per data directory, held for the entire server lifetime. */
public final class ServerInstance implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    private ServerInstance(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    public static ServerInstance acquire(Path directory) throws IOException {
        Files.createDirectories(directory);
        FileChannel channel = FileChannel.open(directory.resolve("backend.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock;
            try { lock = channel.tryLock(); }
            catch (OverlappingFileLockException e) { lock = null; }
            if (lock == null) throw new IOException("此数据目录已有后端实例运行，请勿重复启动");
            return new ServerInstance(channel, lock);
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    @Override
    public synchronized void close() throws IOException {
        try { if (lock.isValid()) lock.release(); }
        finally { channel.close(); }
        // Keep the inode/path: deleting a lock file permits races with another opener.
    }
}
