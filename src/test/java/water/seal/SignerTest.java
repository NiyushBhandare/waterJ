package water.seal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Random;
import water.testkit.Test;

class SignerTest {

    private static final byte[] MESSAGE = "the exact text that was shared".getBytes(UTF_8);

    private static boolean refuses(Path file) {
        try {
            Signer.at(file);
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    @Test void signaturesVerifyOnlyForTheSameKeyAndMessage() {
        Signer a = Signer.ephemeral(), b = Signer.ephemeral();
        byte[] sig = a.sign(MESSAGE);
        isTrue(Signer.verify(a.publicKey(), MESSAGE, sig), "genuine");
        isTrue(!Signer.verify(b.publicKey(), MESSAGE, sig), "another key");
        isTrue(!Signer.verify(a.publicKey(), "the exact text that was shared!".getBytes(UTF_8), sig), "one character added");
        isTrue(!a.fingerprint().equals(b.fingerprint()), "different keys, different fingerprints");
        equal(16, a.fingerprint().length(), "fingerprint is 8 bytes in hex");
    }

    /** Flip every single bit of the signature in turn: none of the 512 variants may verify. */
    @Test void everySingleBitFlipBreaksTheSignature() {
        Signer s = Signer.ephemeral();
        byte[] sig = s.sign(MESSAGE);
        equal(64, sig.length, "Ed25519 signatures are 64 bytes");
        for (int bit = 0; bit < sig.length * 8; bit++) {
            byte[] bad = sig.clone();
            bad[bit / 8] ^= (byte) (1 << (bit % 8));
            isTrue(!Signer.verify(s.publicKey(), MESSAGE, bad), "bit " + bit);
        }
    }

    @Test void verifyNeverThrowsOnGarbage() {
        Random rng = new Random(1);
        for (int i = 0; i < 2_000; i++) {
            byte[] key = new byte[rng.nextInt(80)], sig = new byte[rng.nextInt(100)];
            rng.nextBytes(key);
            rng.nextBytes(sig);
            isTrue(!Signer.verify(key, MESSAGE, sig), "random bytes verified?");
        }
        isTrue(!Signer.verify(new byte[0], new byte[0], new byte[0]), "all empty");
    }

    @Test void keyFileIsCreatedPrivateAndReloaded() throws Exception {
        Path dir = Files.createTempDirectory("waterj-test");
        Path file = dir.resolve("deeper").resolve("signing.key");
        Signer first = Signer.at(file);
        equal("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)), "owner-only permissions");
        equal("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())), "and a private folder around it");
        Signer again = Signer.at(file);
        equal(first.fingerprint(), again.fingerprint(), "same identity after reload");
        isTrue(Signer.verify(first.publicKey(), MESSAGE, again.sign(MESSAGE)), "the reloaded key signs for the same public key");
    }

    /** The rule ssh applies: a private key other users can read is not trusted. */
    @Test void refusesAKeyFileOthersCanRead() throws Exception {
        Path file = Files.createTempDirectory("waterj-test").resolve("signing.key");
        Signer.at(file);
        for (String perms : new String[] {"rw-r--r--", "rw-rw----", "rw----r--", "rwxrwxrwx"}) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(perms));
            isTrue(refuses(file), perms + " should be refused");
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        isTrue(!refuses(file), "fine again once it is private");
    }

    @Test void refusesADamagedKeyFile() throws Exception {
        Path dir = Files.createTempDirectory("waterj-test");
        String[] damaged = {"", "not a key\n", "AAAA\nBBBB\n", "one line only"};
        for (int i = 0; i < damaged.length; i++) {
            Path file = dir.resolve("k" + i);
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, damaged[i]);
            isTrue(refuses(file), "damaged case " + i);
            equal(damaged[i], Files.readString(file), "and the file is left as it was, not overwritten");
        }
        // A private key paired with someone else's public key must be noticed too.
        Path a = dir.resolve("a"), b = dir.resolve("b");
        Signer.at(a);
        Signer.at(b);
        Files.writeString(a, Files.readAllLines(a).get(0) + "\n" + Files.readAllLines(b).get(1) + "\n");
        isTrue(refuses(a), "mismatched halves");
    }
}
