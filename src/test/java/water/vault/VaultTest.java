package water.vault;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import water.Workspace;
import water.testkit.Test;

class VaultTest {

    interface Body { void run(Path vault, Path outside) throws Exception; }

    /** A fresh vault folder and a folder outside it, both deleted afterwards. */
    static void withVault(Body body) throws Exception {
        Path base = Files.createTempDirectory("water-vault-test");
        Path vault = Files.createDirectory(base.resolve("My Vault")), outside = Files.createDirectory(base.resolve("outside"));
        try {
            body.run(vault, outside);
        } finally {
            try (Stream<Path> all = Files.walk(base)) {
                for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    static void put(Path vault, String rel, String text) throws IOException { put(vault, rel, text.getBytes(UTF_8)); }

    static void put(Path vault, String rel, byte[] bytes) throws IOException {
        Path p = vault.resolve(rel);
        Files.createDirectories(p.getParent());
        boolean existed = Files.exists(p);
        FileTime before = existed ? Files.getLastModifiedTime(p) : null;
        Files.write(p, bytes);
        if (existed) Files.setLastModifiedTime(p, FileTime.fromMillis(before.toMillis() + 5_000));      // a visible change
    }

    static byte[] docx() throws IOException {
        try (InputStream in = VaultTest.class.getResourceAsStream("/convert/pandoc.docx")) { return in.readAllBytes(); }
    }

    static List<String> names(Workspace w) {
        return w.state().docs().stream().map(Workspace.DocInfo::name).sorted().toList();
    }

    @Test void readsNotesAndLeavesTheRestAlone() throws Exception {
        withVault((vault, outside) -> {
            put(vault, "Notes/ice.md", "Ice is frozen water.\n\nGlaciers are rivers of ice.");
            put(vault, "Papers/glaciers.docx", docx());
            put(vault, ".obsidian/workspace.json", "{}");
            put(vault, ".trash/old.md", "deleted note");
            put(vault, "Water/contexts/old context.md", "Water's own output is never read back in");
            put(vault, "picture.png", new byte[] {1, 2, 3});
            put(outside, "secret.md", "outside the vault");
            Files.createSymbolicLink(vault.resolve("link.md"), outside.resolve("secret.md"));
            Files.createSymbolicLink(vault.resolve("Linked folder"), outside);

            Workspace w = new Workspace();
            Vault v = new Vault(vault, w);
            equal(2, v.sync(), "two changes on first look");
            equal(List.of("Notes/ice.md", "Papers/glaciers.docx"), names(w), "notes and documents; no hidden folders, no links, no Water/");
            equal("docx", w.state().docs().stream().filter(d -> d.name().endsWith(".docx")).findFirst().orElseThrow().format(), "converted");

            Path mirror = vault.resolve("Water/converted/Papers/glaciers.docx.md");
            isTrue(Files.exists(mirror), "a Markdown copy of the Word file, so Obsidian can search it");
            String m = Files.readString(mirror);
            isTrue(m.startsWith("---\nwater: converted\nsource: \"[[Papers/glaciers.docx]]\""), "linked back to its source: " + m);
            isTrue(m.contains("# Glaciers and valleys"), "with the converted text");
            equal(0, v.sync(), "nothing changed, nothing done: the copy is not read back in");
            equal(2, v.status().notes(), "status: notes");
            equal(1, v.status().converted(), "status: converted files");
        });
    }

    @Test void keepsUpWithChanges() throws Exception {
        withVault((vault, outside) -> {
            put(vault, "ice.md", "Ice is frozen water.");
            put(vault, "Papers/glaciers.docx", docx());
            Workspace w = new Workspace();
            Vault v = new Vault(vault, w);
            v.sync();
            put(vault, "ice.md", "Ice is frozen water, and it floats.");
            put(vault, "new.md", "A new note.");
            equal(2, v.sync(), "one edited, one added");
            isTrue(w.text(w.state().docs().stream().filter(d -> d.name().equals("ice.md")).findFirst().orElseThrow().id()).contains("floats"),
                    "the edit is picked up");
            Files.delete(vault.resolve("ice.md"));
            Files.delete(vault.resolve("Papers/glaciers.docx"));
            equal(2, v.sync(), "two deleted");
            equal(List.of("new.md"), names(w), "gone from Water too");
            isTrue(!Files.exists(vault.resolve("Water/converted/Papers/glaciers.docx.md")), "and the copy Water made goes with its source");

            put(vault, "broken.pdf", "%PDF-1.4 not really".getBytes(UTF_8));
            v.sync();
            isTrue(v.status().problems().stream().anyMatch(p -> p.startsWith("broken.pdf:")), "a file Water can't read is reported, not fatal");
        });
    }

    @Test void savedContextsGoInsideWaterOnly() throws Exception {
        withVault((vault, outside) -> {
            put(vault, "Notes/ice.md", "The glacier holds old ice.\n\nA glacier grinds rock with ice.");
            Workspace w = new Workspace();
            w.add("upload.txt", "The glacier moves slowly downhill.".getBytes(UTF_8));
            Vault v = new Vault(vault, w);
            v.sync();
            Workspace.CompileReport r = w.compile(1000, 30, 0.5, "glacier \"ice\"", false);
            String path = v.save(r, null, w.state());
            isTrue(path.startsWith("Water/contexts/") && path.endsWith(" glacier ice.md"), "named by date and purpose: " + path);
            String note = Files.readString(vault.resolve(path));
            isTrue(note.contains("purpose: \"glacier \\\"ice\\\"\""), "quotes escaped in the front matter");
            isTrue(note.contains("  - \"[[Notes/ice]]\""), "vault sources are links");
            isTrue(note.contains("  - \"upload.txt\""), "other sources by name");
            isTrue(note.endsWith(r.text() + "\n"), "then the context itself");
            String second = v.save(r, null, w.state());
            isTrue(!second.equals(path) && second.endsWith(" 2.md"), "a second save never overwrites the first: " + second);
            try {
                v.save(r, "not-a-ticket", w.state());
                throw new AssertionError("a ticket that does not match must be refused");
            } catch (IOException expected) {
                isTrue(expected.getMessage().contains("ticket"), expected.getMessage());
            }
        });
    }

    @Test void applyingAnEditBacksUpFirstAndNeverClobbers() throws Exception {
        withVault((vault, outside) -> {
            put(vault, "Notes/ice.md", "Ice is frozen water.\n\nGlaciers are rivers of ice.\n");
            Workspace w = new Workspace();
            Vault v = new Vault(vault, w);
            v.sync();
            w.edit(0, 1, "Glaciers are slow rivers of ice.");
            Vault.Applied done = v.apply(0);
            equal("Ice is frozen water.\n\nGlaciers are slow rivers of ice.\n", Files.readString(vault.resolve("Notes/ice.md")), "the note now says it");
            isTrue(done.backup().startsWith("Water/backups/Notes/ice ") && done.backup().endsWith(".md"), "backup path: " + done.backup());
            equal("Ice is frozen water.\n\nGlaciers are rivers of ice.\n", Files.readString(vault.resolve(done.backup())), "the backup is the original, byte for byte");
            isTrue(!w.state().docs().get(0).edited(), "the edit is done: Water reads the note as written");

            w.edit(0, 1, "Glaciers are very slow rivers of ice.");
            put(vault, "Notes/ice.md", "Someone wrote this in Obsidian meanwhile.\n");
            try {
                v.apply(0);
                throw new AssertionError("must refuse");
            } catch (IOException expected) {
                isTrue(expected.getMessage().contains("changed since you edited"), expected.getMessage());
            }
            equal("Someone wrote this in Obsidian meanwhile.\n", Files.readString(vault.resolve("Notes/ice.md")), "their newer words are kept");
            isTrue(w.state().docs().get(0).stale(), "and the edit is marked stale for you to look at");
            try (Stream<Path> backups = Files.list(vault.resolve("Water/backups/Notes"))) {
                equal(1, backups.count(), "no backup was made for the refused write");
            }
            w.add("upload.txt", "Uploaded.".getBytes(UTF_8));
            w.edit(1, 0, "Uploaded and edited.");
            try {
                v.apply(1);
                throw new AssertionError("must refuse");
            } catch (IOException expected) {
                isTrue(expected.getMessage().contains("nothing to write back"), "an upload has no note to write to");
            }
        });
    }

    @Test void writesNeverEscapeTheFolder() throws Exception {
        withVault((vault, outside) -> {
            for (String bad : new String[] {"../x.md", "a/../../x.md", ".hidden/x.md", "/etc/x", "a//b.md", "C:x.md", "a\\b.md", "a/\u0007.md", ""}) {
                try {
                    SafeFiles.write(vault, bad, new byte[] {1}, false);
                    throw new AssertionError("wrote " + bad);
                } catch (IOException expected) {
                    // refused
                }
            }
            Files.createSymbolicLink(vault.resolve("Water"), outside);       // a hostile Water folder
            try {
                SafeFiles.write(vault, "Water/contexts/x.md", new byte[] {1}, false);
                throw new AssertionError("followed a link out of the vault");
            } catch (IOException expected) {
                try (Stream<Path> files = Files.list(outside)) { equal(0, files.count(), "nothing written outside"); }
            }
            Files.delete(vault.resolve("Water"));
            put(outside, "target.md", "outside");
            Files.createDirectories(vault.resolve("Water"));
            Files.createSymbolicLink(vault.resolve("Water/x.md"), outside.resolve("target.md"));
            try {
                SafeFiles.write(vault, "Water/x.md", "overwritten".getBytes(UTF_8), true);
                throw new AssertionError("wrote through a link");
            } catch (IOException expected) {
                equal("outside", Files.readString(outside.resolve("target.md")), "the link's target is untouched");
            }
            try {
                SafeFiles.read(vault, "Water/x.md", 100);
                throw new AssertionError("read through a link");
            } catch (IOException expected) {
                // refused
            }
        });
    }

    @Test void namesAndQuotes() {
        equal("[[Notes/ice]]", Vault.link("Notes/ice.md"), "notes link without .md");
        equal("[[Papers/a.pdf]]", Vault.link("Papers/a.pdf"), "other files keep their extension");
        equal("\"a \\\"b\\\" \\\\ c\\nd\"", Vault.quote("a \"b\" \\ c\nd"), "YAML escaping");
        equal("how glaciers shape valleys", Vault.slug("how glaciers / shape: valleys?"), "file-safe names");
        equal("context", Vault.slug("///"), "never empty");
    }
}
