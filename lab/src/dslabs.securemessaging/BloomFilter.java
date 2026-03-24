package dslabs.securemessaging;

import java.io.Serializable;
import java.util.BitSet;
import java.util.Objects;

/**
 * Simple Bloom filter for envelope deduplication (Section 4.1).
 * Uses deterministic hash functions based on String.hashCode().
 * Sized for dslabs testing (not 10M entries as in production).
 */
public class BloomFilter implements Serializable {
    private final BitSet bits;
    private final int size;
    private final int numHashFunctions;
    private int count;

    public BloomFilter(int size, int numHashFunctions) {
        this.size = size;
        this.bits = new BitSet(size);
        this.numHashFunctions = numHashFunctions;
        this.count = 0;
    }

    public void add(String item) {
        for (int i = 0; i < numHashFunctions; i++) {
            bits.set(hash(item, i));
        }
        count++;
    }

    public boolean mightContain(String item) {
        for (int i = 0; i < numHashFunctions; i++) {
            if (!bits.get(hash(item, i))) {
                return false;
            }
        }
        return true;
    }

    public int getCount() {
        return count;
    }

    public void clear() {
        bits.clear();
        count = 0;
    }

    private int hash(String item, int seed) {
        int h = item.hashCode();
        // Spread bits with a multiplicative hash per seed
        h = h * 31 + seed;
        h = h ^ (h >>> 16);
        return Math.abs(h % size);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof BloomFilter)) return false;
        BloomFilter that = (BloomFilter) o;
        return size == that.size && numHashFunctions == that.numHashFunctions
                && count == that.count && bits.equals(that.bits);
    }

    @Override
    public int hashCode() {
        return Objects.hash(bits, size, numHashFunctions, count);
    }

    @Override
    public String toString() {
        return "BloomFilter(size=" + size + ", count=" + count + ")";
    }
}
