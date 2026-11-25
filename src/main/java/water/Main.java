package water;

import java.net.BindException;
import java.nio.file.Files;
import java.nio.file.Path;
import water.api.Server;

/** Starts Water on this machine. Usage: {@code java water.Main [port] [--vault <folder>]}. */
public final class Main {

    /** Water's molar mass is 18.015 g/mol. */
    static final int DEFAULT_PORT = 18015;

    public static void main(String[] args) throws Exception {
        int port = DEFAULT_PORT;
        Path vault = null;
        Path bigCorpus = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--vault")) {
                if (i + 1 >= args.length) fail("--vault needs a folder: ./run.sh --vault ~/Documents/MyVault");
                vault = Path.of(args[++i]);
                if (!Files.isDirectory(vault)) fail("Not a folder: " + vault);
                continue;
            }
            if (args[i].equals("--big")) {
                if (i + 1 >= args.length) fail("--big needs a folder: water ui --big /path/to/archive");
                bigCorpus = Path.of(args[++i]);
                if (!Files.isDirectory(bigCorpus)) fail("Not a folder: " + bigCorpus);
                continue;
            }
            try {
                port = Integer.parseInt(args[i]);
            } catch (NumberFormatException e) {
                port = -1;
            }
            if (port < 1 || port > 65535) fail("Usage: water ui [port] [--vault <folder>] [--big <folder>]");
        }
        // The signing key is created at your first share. With a vault, Water also writes inside its Water/ folder.
        Path keyFile = Path.of(System.getProperty("user.home"), ".waterj", "signing.key");
        SessionStore session = (vault == null && bigCorpus == null) ? new SessionStore(SessionStore.defaultPath()) : null;
        BriefingStore briefings = new BriefingStore(BriefingStore.defaultPath());
        try {
            Server server = new Server(port, keyFile, vault, session, briefings, bigCorpus);
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(server::close));
            System.out.println("Water is running at " + server.url());
            if (server.vault() != null) {
                System.out.println("Watching " + server.vault().root() + " (" + server.vault().status().notes() + " notes). "
                        + "Water writes only inside its " + water.vault.Vault.FOLDER + "/ folder there, and to a note only when you apply an edit.");
            }
            if (bigCorpus != null) {
                BigCorpus.Stats bs = server.bigStats();
                if (bs != null) {
                    System.out.printf("Big Corpus attached: %s (%,d files · %.1f MB -> %d loaded in %.0f ms)%n",
                            bigCorpus.toAbsolutePath().normalize(), bs.scannedFiles(),
                            bs.scannedBytes() / (1024.0 * 1024.0), bs.loadedFiles(), bs.scanMs());
                }
            }
            System.out.println("Local only: nothing leaves this machine. Press Ctrl+C to stop.");
        } catch (BindException e) {
            fail("Port " + port + " is already in use. Try: ./run.sh " + (port + 1));
        }
    }

    private static void fail(String message) {
        System.err.println(message);
        System.exit(2);
    }
}
