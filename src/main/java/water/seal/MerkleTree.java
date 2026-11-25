package water.seal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Sorted, domain-separated SHA-256 Merkle tree supporting both inclusion and exclusion proofs
 * (Phase 6 cryptographic auditability).
 *
 * <p>Uses RFC 6962 domain separation ({@code 0x00} leaf prefix, {@code 0x01} internal node prefix)
 * so an internal node can never be forged as a leaf. Because leaves are sorted lexicographically by
 * canonical key (e.g. {@code "file.md ¶2"}), proving a key was <b>NOT</b> shared requires revealing
 * only the inclusion proof(s) of its immediate sorted neighbor(s) — zero plaintext of the prompt
 * is ever disclosed.
 */
public final class MerkleTree {

    private static final byte LEAF_PREFIX = 0x00;
    private static final byte NODE_PREFIX = 0x01;
    public static final String EMPTY_ROOT = sha256Hex(new byte[0]);

    /** One canonical sorted leaf: {@code key} (e.g. "glaciers.txt ¶2") and its content SHA-256 hex. */
    public record Leaf(String key, String valueSha256) {}

    /** One sibling hash along a Merkle path. {@code leftSibling == true} means sibling hashes on the left. */
    public record Step(String siblingHex, boolean leftSibling) {}

    /** O(log N) proof that {@code leaf} is present at {@code index} in a tree with {@code rootHex}. */
    public record InclusionProof(String rootHex, int index, int leafCount, Leaf leaf, List<Step> path) {}

    /**
     * Proof that {@code targetKey} is NOT present in {@code rootHex}.
     *
     * <ul>
     *   <li>Empty tree: {@code predecessor == null && successor == null && rootHex.equals(EMPTY_ROOT)}.</li>
     *   <li>Below minimum: {@code predecessor == null && successor.index() == 0 && targetKey < successor.key}.</li>
     *   <li>Above maximum: {@code successor == null && predecessor.index() == leafCount - 1 && targetKey > predecessor.key}.</li>
     *   <li>Between neighbors: {@code predecessor.index() + 1 == successor.index()} and
     *       {@code predecessor.key < targetKey < successor.key}.</li>
     * </ul>
     */
    public record ExclusionProof(String rootHex, String targetKey,
                                 InclusionProof predecessor, InclusionProof successor) {}

    private final List<Leaf> leaves;
    private final List<byte[][]> levels; // level 0 = leaf hashes, last level = {root}
    private final String rootHex;

    private MerkleTree(List<Leaf> leaves, List<byte[][]> levels, String rootHex) {
        this.leaves = leaves;
        this.levels = levels;
        this.rootHex = rootHex;
    }

    /** Builds a sorted Merkle tree. Duplicate keys are deduplicated deterministically by keeping the last entry. */
    public static MerkleTree of(List<Leaf> rawLeaves) {
        if (rawLeaves == null || rawLeaves.isEmpty()) {
            return new MerkleTree(List.of(), List.of(), EMPTY_ROOT);
        }
        List<Leaf> sorted = new ArrayList<>(rawLeaves);
        sorted.sort(Comparator.comparing(Leaf::key));
        List<Leaf> unique = new ArrayList<>(sorted.size());
        for (Leaf l : sorted) {
            if (!unique.isEmpty() && unique.get(unique.size() - 1).key().equals(l.key())) {
                unique.set(unique.size() - 1, l);
            } else {
                unique.add(l);
            }
        }

        List<byte[][]> levels = new ArrayList<>();
        byte[][] cur = new byte[unique.size()][];
        for (int i = 0; i < unique.size(); i++) cur[i] = hashLeaf(unique.get(i));
        levels.add(cur);

        while (cur.length > 1) {
            int nextLen = (cur.length + 1) / 2;
            byte[][] next = new byte[nextLen][];
            for (int i = 0; i < nextLen; i++) {
                byte[] left = cur[2 * i];
                byte[] right = (2 * i + 1 < cur.length) ? cur[2 * i + 1] : left;
                next[i] = hashNode(left, right);
            }
            levels.add(next);
            cur = next;
        }
        return new MerkleTree(List.copyOf(unique), levels, HexFormat.of().formatHex(cur[0]));
    }

    public String rootHex() { return rootHex; }

    public int size() { return leaves.size(); }

    public List<Leaf> leaves() { return leaves; }

    /** Returns an inclusion proof for {@code key}, or {@code null} if {@code key} is absent. */
    public InclusionProof proveInclusion(String key) {
        if (key == null || leaves.isEmpty()) return null;
        int idx = binarySearch(key);
        if (idx < 0) return null;
        return buildInclusionAt(idx);
    }

    /** Returns an exclusion proof for {@code key}, or {@code null} if {@code key} IS present in the tree. */
    public ExclusionProof proveExclusion(String key) {
        if (key == null) throw new IllegalArgumentException("key must not be null");
        if (leaves.isEmpty()) return new ExclusionProof(rootHex, key, null, null);
        int idx = binarySearch(key);
        if (idx >= 0) return null; // key is actually included!
        int insertionPoint = -(idx + 1);
        InclusionProof pred = insertionPoint > 0 ? buildInclusionAt(insertionPoint - 1) : null;
        InclusionProof succ = insertionPoint < leaves.size() ? buildInclusionAt(insertionPoint) : null;
        return new ExclusionProof(rootHex, key, pred, succ);
    }

    /** Independently verifies an inclusion proof against an expected {@code expectedRootHex}. */
    public static boolean verifyInclusion(String expectedRootHex, InclusionProof proof) {
        if (expectedRootHex == null || proof == null || proof.leaf() == null) return false;
        if (proof.leafCount() <= 0 || proof.index() < 0 || proof.index() >= proof.leafCount()) return false;
        if (!expectedRootHex.equals(proof.rootHex())) return false;

        byte[] hash = hashLeaf(proof.leaf());
        int idx = proof.index();
        int levelSize = proof.leafCount();
        for (Step step : proof.path()) {
            byte[] sib;
            try {
                sib = HexFormat.of().parseHex(step.siblingHex());
            } catch (IllegalArgumentException e) {
                return false;
            }
            if (sib.length != 32) return false;
            boolean expectedLeftSibling = (idx & 1) == 1;
            if (step.leftSibling() != expectedLeftSibling) return false;
            hash = step.leftSibling() ? hashNode(sib, hash) : hashNode(hash, sib);
            idx >>>= 1;
            levelSize = (levelSize + 1) / 2;
        }
        if (levelSize != 1 || idx != 0) return false;
        byte[] expectedBytes;
        try {
            expectedBytes = HexFormat.of().parseHex(expectedRootHex);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(hash, expectedBytes);
    }

    /** Independently verifies an exclusion proof against {@code expectedRootHex}. */
    public static boolean verifyExclusion(String expectedRootHex, ExclusionProof proof) {
        if (expectedRootHex == null || proof == null || proof.targetKey() == null) return false;
        if (!expectedRootHex.equals(proof.rootHex())) return false;

        InclusionProof pred = proof.predecessor();
        InclusionProof succ = proof.successor();
        if (pred == null && succ == null) {
            return EMPTY_ROOT.equals(expectedRootHex);
        }
        if (pred != null && !verifyInclusion(expectedRootHex, pred)) return false;
        if (succ != null && !verifyInclusion(expectedRootHex, succ)) return false;

        String key = proof.targetKey();
        if (pred == null) {
            return succ.index() == 0 && key.compareTo(succ.leaf().key()) < 0;
        }
        if (succ == null) {
            return pred.index() == pred.leafCount() - 1 && key.compareTo(pred.leaf().key()) > 0;
        }
        return pred.leafCount() == succ.leafCount()
                && pred.index() + 1 == succ.index()
                && pred.leaf().key().compareTo(key) < 0
                && key.compareTo(succ.leaf().key()) < 0;
    }

    private InclusionProof buildInclusionAt(int leafIndex) {
        List<Step> path = new ArrayList<>();
        int idx = leafIndex;
        for (int lvl = 0; lvl < levels.size() - 1; lvl++) {
            byte[][] nodes = levels.get(lvl);
            boolean leftSibling = (idx & 1) == 1;
            int sibIdx = leftSibling ? idx - 1 : Math.min(idx + 1, nodes.length - 1);
            path.add(new Step(HexFormat.of().formatHex(nodes[sibIdx]), leftSibling));
            idx >>>= 1;
        }
        return new InclusionProof(rootHex, leafIndex, leaves.size(), leaves.get(leafIndex), List.copyOf(path));
    }

    private int binarySearch(String key) {
        int lo = 0, hi = leaves.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = leaves.get(mid).key().compareTo(key);
            if (cmp < 0) lo = mid + 1;
            else if (cmp > 0) hi = mid - 1;
            else return mid;
        }
        return -(lo + 1);
    }

    private static byte[] hashLeaf(Leaf leaf) {
        byte[] k = leaf.key().getBytes(StandardCharsets.UTF_8);
        byte[] v = leaf.valueSha256().getBytes(StandardCharsets.UTF_8);
        byte[] buf = new byte[1 + k.length + 1 + v.length];
        buf[0] = LEAF_PREFIX;
        System.arraycopy(k, 0, buf, 1, k.length);
        buf[1 + k.length] = 0x00;
        System.arraycopy(v, 0, buf, 2 + k.length, v.length);
        return sha256(buf);
    }

    private static byte[] hashNode(byte[] left, byte[] right) {
        byte[] buf = new byte[1 + left.length + right.length];
        buf[0] = NODE_PREFIX;
        System.arraycopy(left, 0, buf, 1, left.length);
        System.arraycopy(right, 0, buf, 1 + left.length, right.length);
        return sha256(buf);
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(sha256(data));
    }
}
