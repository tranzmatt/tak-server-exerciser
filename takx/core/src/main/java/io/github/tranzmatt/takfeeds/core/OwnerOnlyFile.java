package io.github.tranzmatt.takfeeds.core;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * Writes a file that only its owner can read, in a folder only its owner can enter. The file is created under a
 * temporary name with those permissions from the start and then moved into place, so there is never a moment when
 * it is readable by others, and a crash never leaves half a file. Without POSIX permissions it is best effort.
 */
final class OwnerOnlyFile {
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private OwnerOnlyFile() {}

    static void write(Path file, byte[] data) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Path temp = null;
        try {
            if (POSIX) {
                FileAttribute<?> dirOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
                Files.createDirectories(dir, dirOnly);
                FileAttribute<?> fileOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
                temp = Files.createTempFile(dir, "tak-feeds", ".tmp", fileOnly);
            } else {
                Files.createDirectories(dir);
                temp = Files.createTempFile(dir, "tak-feeds", ".tmp");
                File f = temp.toFile();
                f.setReadable(false, false);
                f.setWritable(false, false);
                f.setExecutable(false, false);
                f.setReadable(true, true);
                f.setWritable(true, true);
            }
            Files.write(temp, data);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // nothing more can be done about a leftover temporary file
                }
            }
        }
    }
}
