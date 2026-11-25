package water.vault;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;

/**
 * Reading and writing inside one folder, and only inside it.
 *
 * <p>Paths come in as "/"-separated names relative to the folder. Each name is checked (no
 * "..", no hidden names, no separators or control characters), every existing step of the path
 * must be a real directory rather than a symbolic link, and files are opened without following
 * links. Writes go to a temporary file in the same directory first and are then renamed into
 * place in one atomic step, so a crash or a full disk can never leave a half-written note.
 */
final class SafeFiles {
    private SafeFiles() {}

    static final int MAX_NAME = 200;

    /** The names of a relative path, each one checked. */
    static List<String> names(String relative) throws IOException {
        if (relative == null || relative.isEmpty() || relative.length() > 1024) throw new IOException("bad path");
        List<String> names = List.of(relative.split("/", -1));
        for (String n : names) {
            if (n.isEmpty() || n.equals(".") || n.equals("..") || n.startsWith(".") || n.length() > MAX_NAME
                    || n.chars().anyMatch(c -> c < 32 || c == 127 || c == '\\' || c == ':'))
                throw new IOException("bad path: " + relative);
        }
        return names;
    }

    /** The file at {@code relative} under {@code root}, after checking that no step of it is a link. */
    static Path existing(Path root, String relative) throws IOException {
        Path p = root;
        for (String n : names(relative)) {
            p = p.resolve(n);
            if (Files.isSymbolicLink(p)) throw new IOException("refusing a symbolic link: " + relative);
        }
        if (!p.normalize().startsWith(root)) throw new IOException("outside the folder: " + relative);
        return p;
    }

    /** Reads at most {@code max} bytes of a regular file, never following a link. */
    static byte[] read(Path root, String relative, long max) throws IOException {
        Path p = existing(root, relative);
        try (InputStream in = Channels.newInputStream(Files.newByteChannel(p, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
            byte[] bytes = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max + 1));
            if (bytes.length > max) throw new IOException("larger than " + (max >> 20) + " MB");
            return bytes;
        }
    }

    /**
     * Writes {@code content} to {@code relative} under {@code root}, creating directories as
     * needed. With {@code replace} false, an existing file is never overwritten.
     */
    static Path write(Path root, String relative, byte[] content, boolean replace) throws IOException {
        List<String> names = names(relative);
        Path dir = root;
        for (String n : names.subList(0, names.size() - 1)) {
            dir = dir.resolve(n);
            if (Files.isSymbolicLink(dir)) throw new IOException("refusing a symbolic link: " + relative);
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("not a folder: " + dir.getFileName());
            } else {
                Files.createDirectory(dir);
            }
        }
        Path file = dir.resolve(names.get(names.size() - 1));
        if (!file.normalize().startsWith(root)) throw new IOException("outside the folder: " + relative);
        if (Files.isSymbolicLink(file)) throw new IOException("refusing a symbolic link: " + relative);
        if (!replace && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(relative);
        Path tmp = Files.createTempFile(dir, ".water-", ".tmp");
        try {
            Files.write(tmp, content);
            if (replace) Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return file;
    }
}
