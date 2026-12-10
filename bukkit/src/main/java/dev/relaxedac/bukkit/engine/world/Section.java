package dev.relaxedac.bukkit.engine.world;

/**
 * A 16x16x16 block section stored the way the server sends it: single value, or a palette with
 * packed indices (4–8 bits per block), or direct 16-bit state ids. A typical section is 2–4 KB,
 * a whole chunk column 16–64 KB. Not thread-safe: owned by one player's Netty thread.
 */
public final class Section {
    private static final int SIZE = 4096;

    private int single;          // >= 0 when uniform
    private int[] palette;       // palette mode
    private int paletteSize;
    private long[] data;         // packed palette indices (vanilla "SimpleBitStorage" layout)
    private int bits;
    private char[] direct;       // direct mode
    /** Interned sections are shared between players and must be copied before mutation. */
    private boolean shared;

    private Section(int single) {
        this.single = single;
    }

    public boolean isShared() { return shared; }

    Section markShared() {
        shared = true;
        return this;
    }

    /** Private, mutable deep copy (copy-on-write for shared sections). */
    public Section copy() {
        Section s = new Section(single);
        s.bits = bits;
        s.paletteSize = paletteSize;
        if (palette != null) s.palette = palette.clone();
        if (data != null) s.data = data.clone();
        if (direct != null) s.direct = direct.clone();
        return s;
    }

    public static Section uniform(int state) {
        return new Section(state);
    }

    /** Palette mode from network data (vanilla layout: values never span longs). */
    public static Section paletted(int bits, int[] palette, long[] data) {
        Section s = new Section(-1);
        s.bits = bits;
        s.palette = palette;
        s.paletteSize = palette.length;
        s.data = data;
        return s;
    }

    /** Direct (global palette) mode from network data. */
    public static Section global(int bits, long[] data) {
        Section s = new Section(-1);
        char[] d = new char[SIZE];
        int perLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        for (int i = 0; i < SIZE; i++) {
            long word = data[i / perLong];
            d[i] = (char) ((word >>> ((i % perLong) * bits)) & mask);
        }
        s.direct = d;
        return s;
    }

    private static int index(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }

    public int get(int x, int y, int z) {
        if (single >= 0) return single;
        int i = index(x, y, z);
        if (direct != null) return direct[i];
        int perLong = 64 / bits;
        long word = data[i / perLong];
        int pi = (int) ((word >>> ((i % perLong) * bits)) & ((1L << bits) - 1L));
        return pi < paletteSize ? palette[pi] : 0;
    }

    public void set(int x, int y, int z, int state) {
        if (shared) throw new IllegalStateException("shared section must be copied before mutation");
        int i = index(x, y, z);
        if (single >= 0) {
            if (single == state) return;
            // promote to a 4-bit palette
            palette = new int[16];
            palette[0] = single;
            palette[1] = state;
            paletteSize = 2;
            bits = 4;
            data = new long[SIZE / 16];
            single = -1;
            writeIndex(i, 1);
            return;
        }
        if (direct != null) {
            direct[i] = (char) state;
            return;
        }
        int pi = -1;
        for (int p = 0; p < paletteSize; p++) {
            if (palette[p] == state) { pi = p; break; }
        }
        if (pi < 0) {
            if (paletteSize < (1 << bits) && paletteSize < palette.length) {
                pi = paletteSize;
                palette[paletteSize++] = state;
            } else if (paletteSize < palette.length) {
                pi = paletteSize;
                palette[paletteSize++] = state;
                repack(Math.min(8, bits + 1));
            } else if (bits < 8) {
                int[] np = new int[256];
                System.arraycopy(palette, 0, np, 0, paletteSize);
                palette = np;
                repack(8);
                pi = paletteSize;
                palette[paletteSize++] = state;
            } else {
                toDirect();
                direct[i] = (char) state;
                return;
            }
        }
        writeIndex(i, pi);
    }

    private void writeIndex(int i, int value) {
        int perLong = 64 / bits;
        int li = i / perLong;
        int shift = (i % perLong) * bits;
        long mask = ((1L << bits) - 1L) << shift;
        data[li] = (data[li] & ~mask) | (((long) value << shift) & mask);
    }

    private void repack(int newBits) {
        if (newBits == bits) return;
        int[] values = new int[SIZE];
        int perLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        for (int i = 0; i < SIZE; i++) values[i] = (int) ((data[i / perLong] >>> ((i % perLong) * bits)) & mask);
        bits = newBits;
        data = new long[(SIZE + (64 / bits) - 1) / (64 / bits)];
        for (int i = 0; i < SIZE; i++) writeIndex(i, values[i]);
        if (palette.length < (1 << bits)) {
            int[] np = new int[1 << bits];
            System.arraycopy(palette, 0, np, 0, paletteSize);
            palette = np;
        }
    }

    private void toDirect() {
        char[] d = new char[SIZE];
        for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) d[index(x, y, z)] = (char) get(x, y, z);
        direct = d;
        palette = null;
        data = null;
    }

    /** Approximate heap footprint, for /rac debug. */
    public int memoryBytes() {
        if (single >= 0) return 16;
        if (direct != null) return SIZE * 2 + 16;
        return data.length * 8 + palette.length * 4 + 32;
    }
}
