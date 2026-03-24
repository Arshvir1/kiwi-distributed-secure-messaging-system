package dslabs.securemessaging;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Bounded LRU set for exact deduplication (Section 4.1 Layer 1).
 * Evicts the least-recently-used entry when capacity is exceeded.
 */
public class LRUSet<T> implements Serializable {
    private final int maxSize;
    private final LinkedHashMap<T, Boolean> map;

    @SuppressWarnings("serial")
    public LRUSet(int maxSize) {
        this.maxSize = maxSize;
        // accessOrder=true so that gets move entries to the tail
        this.map = new LinkedHashMap<T, Boolean>(maxSize + 1, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<T, Boolean> eldest) {
                return size() > LRUSet.this.maxSize;
            }
        };
    }

    public void add(T item) {
        map.put(item, Boolean.TRUE);
    }

    public boolean contains(T item) {
        return map.containsKey(item);
    }

    public int size() {
        return map.size();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof LRUSet)) return false;
        LRUSet<?> that = (LRUSet<?>) o;
        return maxSize == that.maxSize && map.equals(that.map);
    }

    @Override
    public int hashCode() {
        return Objects.hash(maxSize, map);
    }

    @Override
    public String toString() {
        return "LRUSet(size=" + map.size() + "/" + maxSize + ")";
    }
}
