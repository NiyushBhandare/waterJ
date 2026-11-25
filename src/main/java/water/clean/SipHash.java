package water.clean;

/**
 * SipHash-2-4 (Aumasson and Bernstein, 2012): a keyed 64-bit hash.
 *
 * <p>Used instead of {@code hashCode()} because the Bloom filter must stay accurate when an
 * attacker chooses the input. With a public hash, someone can craft documents that all set the
 * same bits and drive the false-positive rate toward 1. With a secret 128-bit key they cannot
 * predict which bits anything sets. Verified against the reference test vectors.
 */
public final class SipHash {

    public record Key(long k0, long k1) {}

    private SipHash() {}

    public static long hash(Key key, byte[] in) {
        long v0 = 0x736f6d6570736575L ^ key.k0();
        long v1 = 0x646f72616e646f6dL ^ key.k1();
        long v2 = 0x6c7967656e657261L ^ key.k0();
        long v3 = 0x7465646279746573L ^ key.k1();

        int len = in.length;
        int end = len & ~7;
        for (int i = 0; i <= end; i += 8) {
            long m;
            if (i < end) {
                m = littleEndian64(in, i);
            } else {                                   // last block: tail bytes + length in top byte
                m = ((long) len) << 56;
                for (int j = end; j < len; j++) m |= (in[j] & 0xffL) << (8 * (j - end));
            }
            v3 ^= m;
            for (int r = 0; r < 2; r++) {
                v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
                v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
                v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
                v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
            }
            v0 ^= m;
        }

        v2 ^= 0xff;
        for (int r = 0; r < 4; r++) {
            v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
            v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
            v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
            v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
        }
        return v0 ^ v1 ^ v2 ^ v3;
    }

    private static long littleEndian64(byte[] b, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xffL);
        return v;
    }
}
