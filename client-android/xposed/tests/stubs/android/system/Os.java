package android.system;

/** Host-only equivalent of the Android atomic rename operation. */
public final class Os {
    public static void rename(String oldPath, String newPath) throws java.io.IOException {
        java.nio.file.Files.move(java.nio.file.Path.of(oldPath), java.nio.file.Path.of(newPath),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
}
