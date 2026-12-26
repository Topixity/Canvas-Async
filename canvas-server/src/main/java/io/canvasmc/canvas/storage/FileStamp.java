package io.canvasmc.canvas.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import org.jspecify.annotations.Nullable;

/**
 * Tells whether a file was modified or replaced since it was looked at the last time.
 */
public record FileStamp(boolean exists, @Nullable FileTime modified, long size, @Nullable Object fileKey) {
    private static final FileStamp MISSING = new FileStamp(false, null, 0L, null);

    public static FileStamp of(final Path file) {
        try {
            final BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return new FileStamp(true, attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
        } catch (final IOException exception) {
            return MISSING;
        }
    }
}
