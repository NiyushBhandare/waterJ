package water.convert;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Reads entries of a zip archive (DOCX, ODT and EPUB are zips) from memory. Nothing is extracted
 * to disk, so entry names are only ever compared, never used as paths. Defends against zip bombs
 * by counting the bytes actually inflated, never trusting the sizes the archive declares.
 */
final class Zip {

    static final int MAX_ENTRIES = 10_000;
    static final long MAX_ENTRY_BYTES = 64L << 20;
    static final long MAX_TOTAL_BYTES = 128L << 20;

    private Zip() {}

    /** The entry names, in archive order. */
    static List<String> names(byte[] zip) throws Converter.Unsupported {
        List<String> out = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                if (out.size() >= MAX_ENTRIES) throw new Converter.Unsupported("an archive with more than " + MAX_ENTRIES + " entries");
                out.add(e.getName());
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new Converter.Unsupported("a damaged zip archive");
        }
        return out;
    }

    /** One entry's bytes. */
    static byte[] read(byte[] zip, String name) throws Converter.Unsupported {
        byte[] found = readOrNull(zip, name);
        if (found == null) throw new Converter.Unsupported("a document missing its " + Tidy.oneLine(name, 80));
        return found;
    }

    /** One entry's bytes, or null if there is no such entry. */
    static byte[] readOrNull(byte[] zip, String name) throws Converter.Unsupported {
        long total = 0;
        int entries = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            byte[] buf = new byte[65536];
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                if (++entries > MAX_ENTRIES) throw new Converter.Unsupported("an archive with more than " + MAX_ENTRIES + " entries");
                boolean wanted = e.getName().equals(name);
                ByteArrayOutputStream out = wanted ? new ByteArrayOutputStream() : null;
                long size = 0;
                for (int n; (n = in.read(buf)) > 0; ) {
                    size += n;
                    total += n;
                    if (size > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES)
                        throw new Converter.Unsupported("an archive that expands to more than " + (MAX_TOTAL_BYTES >> 20) + " MB");
                    if (wanted) out.write(buf, 0, n);
                }
                if (wanted) return out.toByteArray();
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new Converter.Unsupported("a damaged zip archive");
        }
        return null;
    }
}
