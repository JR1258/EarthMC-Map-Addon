package net.townymap.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Writes a file so that it is either the old version or the new one, never half of each.
 *
 * <p>{@code Files.writeString} truncates the file first and then writes, so a crash, a kill or a full
 * disk in between leaves a file that is cut short. For the settings that is the worst kind of damage:
 * the next launch cannot parse it, and an unreadable config used to be replaced with defaults -- the
 * API key, favourites, chunk groups and search history all gone at once. Writing a sibling file and
 * moving it over the old one is a single rename, which the file system either does or does not.
 */
public final class AtomicFiles {

    private AtomicFiles() {}

    public static void writeString(Path path, String content) throws IOException {
        Path dir = path.toAbsolutePath().getParent();
        if (dir != null) Files.createDirectories(dir);
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // A file system without atomic rename: still better than truncating in place.
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
