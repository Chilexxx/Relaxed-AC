package dev.relaxedac.common.cortex;

/** Minimal open-addressing set of longs (packed block positions). Not thread-safe. */
final class LongHashSet {
    private static final long EMPTY = Long.MIN_VALUE;
    private long[] table;
    private int size;
    private int mask;

    LongHashSet(int expected) {
        int cap = Integer.highestOneBit(Math.max(16, expected * 2) - 1) << 1;
        table = new long[cap];
        java.util.Arrays.fill(table, EMPTY);
        mask = cap - 1;
    }

    private static int mix(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        return (int) k;
    }

    boolean add(long k) {
        if (size * 2 >= table.length) grow();
        int i = mix(k) & mask;
        while (true) {
            long v = table[i];
            if (v == EMPTY) {
                table[i] = k;
                size++;
                return true;
            }
            if (v == k) return false;
            i = (i + 1) & mask;
        }
    }

    boolean contains(long k) {
        int i = mix(k) & mask;
        while (true) {
            long v = table[i];
            if (v == EMPTY) return false;
            if (v == k) return true;
            i = (i + 1) & mask;
        }
    }

    int size() {
        return size;
    }

    private void grow() {
        long[] old = table;
        table = new long[old.length * 2];
        java.util.Arrays.fill(table, EMPTY);
        mask = table.length - 1;
        size = 0;
        for (long v : old) if (v != EMPTY) add(v);
    }

    /** Packs a block position like vanilla BlockPos (x, z: 26 bits; y: 12 bits). */
    static long pack(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    static int unpackX(long p) {
        return (int) (p >> 38);
    }

    static int unpackY(long p) {
        return (int) (p << 52 >> 52);
    }

    static int unpackZ(long p) {
        return (int) (p << 26 >> 38);
    }
}
