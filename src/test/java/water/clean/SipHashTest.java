package water.clean;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import water.testkit.Test;

/** Reference vectors from the SipHash paper and the reference implementation (key = 00 01 .. 0f). */
class SipHashTest {

    private static final SipHash.Key KEY = new SipHash.Key(0x0706050403020100L, 0x0f0e0d0c0b0a0908L);

    private static byte[] counting(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) i;
        return b;
    }

    @Test void emptyMessage() { equal(0x726fdb47dd0e0e31L, SipHash.hash(KEY, counting(0)), "len 0"); }

    @Test void oneByte() { equal(0x74f839c593dc67fdL, SipHash.hash(KEY, counting(1)), "len 1"); }

    @Test void twoBytes() { equal(0x0d6c8009d9a94f5aL, SipHash.hash(KEY, counting(2)), "len 2"); }

    /** The worked example in the paper's appendix: one full block plus a 7-byte tail. */
    @Test void paperExample() { equal(0xa129ca6149be45e5L, SipHash.hash(KEY, counting(15)), "len 15"); }

    @Test void keyChangesOutput() {
        byte[] m = "same input".getBytes();
        isTrue(SipHash.hash(KEY, m) != SipHash.hash(new SipHash.Key(1, 2), m), "different keys, different hash");
    }
}
