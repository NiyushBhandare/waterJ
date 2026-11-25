package water.seal;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * This installation's Ed25519 signing key (the JDK's own implementation).
 *
 * <p>A signature answers one question: was this ticket issued by the holder of this key, and is
 * it unchanged since? The key file is the only thing Water ever writes to disk. It is created
 * readable by its owner alone, and a key file that other users can read is refused, the same
 * rule ssh applies to its keys.
 */
public final class Signer {

    private final PrivateKey privateKey;
    private final byte[] publicKey;      // X.509 encoding

    private Signer(PrivateKey privateKey, byte[] publicKey) {
        this.privateKey = privateKey;
        this.publicKey = publicKey;
    }

    /** A fresh key that lives only in memory. Tickets stay checkable, but the identity is gone on exit. */
    public static Signer ephemeral() {
        try {
            KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            return new Signer(pair.getPrivate(), pair.getPublic().getEncoded());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);      // Ed25519 is required in every JDK since 15
        }
    }

    /** Loads the key at {@code file}, or creates it on first use. */
    public static Signer at(Path file) throws IOException {
        boolean posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
        if (!Files.exists(file)) {
            Signer fresh = ephemeral();
            Path folder = file.toAbsolutePath().getParent();
            // A new folder is private too (like ~/.ssh), so other users cannot even list it.
            if (posix) Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else Files.createDirectories(folder);
            Base64.Encoder b64 = Base64.getEncoder();
            String content = b64.encodeToString(fresh.privateKey.getEncoded()) + "\n" + b64.encodeToString(fresh.publicKey) + "\n";
            // createFile never overwrites and never follows a symlink someone planted at this path.
            if (posix) Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            else Files.createFile(file);
            Files.writeString(file, content);
            return fresh;
        }
        if (posix) {
            Set<PosixFilePermission> others = EnumSet.copyOf(Files.getPosixFilePermissions(file));
            others.removeAll(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            if (!others.isEmpty()) throw new IOException("signing key " + file + " is accessible to other users; run: chmod 600 " + file);
        }
        try {
            List<String> lines = Files.readAllLines(file);
            if (lines.size() < 2) throw new IOException("signing key " + file + " is damaged");
            byte[] pub = Base64.getDecoder().decode(lines.get(1).strip());
            PrivateKey priv = KeyFactory.getInstance("Ed25519")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(lines.get(0).strip())));
            Signer loaded = new Signer(priv, pub);
            byte[] probe = {'w', 'a', 't', 'e', 'r'};
            if (!verify(pub, probe, loaded.sign(probe))) throw new IOException("signing key " + file + " is damaged");
            return loaded;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("signing key " + file + " is damaged");
        }
    }

    public byte[] sign(byte[] message) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(privateKey);
            s.update(message);
            return s.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True only for a well-formed key and a signature that matches. Never throws. */
    public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(publicKey)));
            s.update(message);
            return s.verify(signature);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    public byte[] publicKey() { return publicKey.clone(); }

    public String fingerprint() { return fingerprint(publicKey); }

    /** A short name for a public key: the first 8 bytes of its SHA-256, in hex. */
    public static String fingerprint(byte[] publicKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(publicKey);
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
