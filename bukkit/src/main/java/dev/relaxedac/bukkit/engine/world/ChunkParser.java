package dev.relaxedac.bukkit.engine.world;

/**
 * Parses the section buffer of a 26.x chunk packet ({@code ClientboundLevelChunkPacketData.buffer}).
 * Per section: short nonEmptyBlockCount, short fluidCount, block-state paletted container,
 * biome paletted container. Paletted container: byte bits; palette (single varint, or varint
 * length + varints, or nothing for the global palette); fixed-size long array (no length prefix).
 * <p>
 * Sections already decoded for another player are looked up in the {@link SectionCache} by their
 * raw bytes and shared instead of being decoded again.
 */
public final class ChunkParser {
    private final byte[] buf;
    private int pos;

    private ChunkParser(byte[] buf, int offset) {
        this.buf = buf;
        this.pos = offset;
    }

    public static Section[] parse(byte[] buffer, int sectionCount) {
        return parse(buffer, 0, buffer.length, sectionCount, null);
    }

    public static Section[] parse(byte[] buffer, int offset, int end, int sectionCount, SectionCache cache) {
        ChunkParser p = new ChunkParser(buffer, offset);
        Section[] out = new Section[sectionCount];
        for (int i = 0; i < sectionCount && p.pos < end; i++) {
            p.readShort(); // non-empty block count
            p.readShort(); // fluid count
            int start = p.pos;
            int bits = buffer[start] & 0xFF;
            if (bits == 0) {
                p.pos++;
                int value = p.readVarInt();
                out[i] = cache != null ? cache.uniform(value) : Section.uniform(value);
            } else {
                int blockEnd = p.blockContainerEnd();
                Section cached = cache == null ? null : cache.lookup(buffer, start, blockEnd);
                if (cached != null) {
                    out[i] = cached;
                    p.pos = blockEnd;
                } else {
                    p.pos = start;
                    Section decoded = p.readBlockContainer();
                    out[i] = cache == null ? decoded : cache.intern(buffer, start, blockEnd, decoded);
                }
            }
            p.skipBiomeContainer();
        }
        return out;
    }

    /**
     * The section buffer with its lowest {@code hidden} sections replaced by solid sections of {@code stateId}
     * (their biomes kept), or null when the buffer does not have the expected layout.
     */
    public static byte[] fillLowest(byte[] buffer, int offset, int end, int sectionCount, int hidden, int stateId) {
        hidden = Math.min(hidden, sectionCount);
        ChunkParser p = new ChunkParser(buffer, offset);
        int[] biomeStart = new int[hidden], sectionEnd = new int[hidden];
        for (int i = 0; i < hidden; i++) {
            if (p.pos + 3 > end) return null;
            p.readShort();
            p.readShort();
            if ((buffer[p.pos] & 0xFF) == 0) {
                p.pos++;
                p.readVarInt();
            } else {
                p.pos = p.blockContainerEnd();
            }
            biomeStart[i] = p.pos;
            p.skipBiomeContainer();
            sectionEnd[i] = p.pos;
            if (p.pos > end) return null;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(end - offset + 16);
        for (int i = 0; i < hidden; i++) {
            out.write(0x10); // 4096 blocks, none of them air
            out.write(0x00);
            out.write(0x00); // no fluid
            out.write(0x00);
            out.write(0x00); // single value
            int v = stateId;
            while ((v & ~0x7F) != 0) {
                out.write((v & 0x7F) | 0x80);
                v >>>= 7;
            }
            out.write(v);
            out.write(buffer, biomeStart[i], sectionEnd[i] - biomeStart[i]);
        }
        out.write(buffer, p.pos, end - p.pos);
        return out.toByteArray();
    }

    /**
     * Where each section of a chunk buffer lies: {@code head[i]} its first byte (block count), {@code blocks[i]} its
     * block container, {@code biomes[i]} its biome container, {@code end[i]} the byte after it. Null on a bad layout.
     */
    public record Layout(Section[] sections, int[] head, int[] blocks, int[] biomes, int[] end, int tail) {
    }

    public static Layout layout(byte[] buffer, int offset, int end, int sectionCount) {
        ChunkParser p = new ChunkParser(buffer, offset);
        Section[] secs = new Section[sectionCount];
        int[] head = new int[sectionCount], blocks = new int[sectionCount], biomes = new int[sectionCount], ends = new int[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            if (p.pos + 3 > end) return null;
            head[i] = p.pos;
            p.readShort();
            p.readShort();
            blocks[i] = p.pos;
            secs[i] = p.readBlockContainer();
            biomes[i] = p.pos;
            p.skipBiomeContainer();
            ends[i] = p.pos;
            if (p.pos > end) return null;
        }
        return new Layout(secs, head, blocks, biomes, ends, p.pos);
    }

    /** A block container for 4096 state ids (index y << 8 | z << 4 | x), as the game writes it. */
    public static void writeBlocks(java.io.ByteArrayOutputStream out, int[] states, int globalBits) {
        it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap index = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
        it.unimi.dsi.fastutil.ints.IntArrayList palette = new it.unimi.dsi.fastutil.ints.IntArrayList();
        for (int s : states) if (!index.containsKey(s)) {
            index.put(s, palette.size());
            palette.add(s);
        }
        if (palette.size() == 1) {
            out.write(0);
            writeVarInt(out, palette.getInt(0));
            return;
        }
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
        boolean direct = bits > 8;
        if (direct) bits = globalBits;
        out.write(bits);
        if (!direct) {
            writeVarInt(out, palette.size());
            for (int i = 0; i < palette.size(); i++) writeVarInt(out, palette.getInt(i));
        }
        int perLong = 64 / bits, longs = (4096 + perLong - 1) / perLong;
        for (int l = 0; l < longs; l++) {
            long v = 0;
            for (int k = 0; k < perLong; k++) {
                int i = l * perLong + k;
                if (i >= 4096) break;
                long e = direct ? states[i] : index.get(states[i]);
                v |= e << (k * bits);
            }
            for (int b = 7; b >= 0; b--) out.write((int) (v >>> (b * 8)) & 0xFF);
        }
    }

    private static void writeVarInt(java.io.ByteArrayOutputStream out, int v) {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    /** End offset of the block container starting at {@code pos}, without decoding it. */
    private int blockContainerEnd() {
        int save = pos;
        int bits = readUnsignedByte();
        if (bits <= 8) {
            int len = readVarInt();
            for (int i = 0; i < len; i++) readVarInt();
        }
        int perLong = 64 / bits;
        int longs = (4096 + perLong - 1) / perLong;
        int end = pos + longs * 8;
        pos = save;
        return end;
    }

    private Section readBlockContainer() {
        int bits = readUnsignedByte();
        if (bits == 0) {
            int value = readVarInt();
            return Section.uniform(value);
        }
        if (bits <= 8) {
            int len = readVarInt();
            int[] palette = new int[len];
            for (int i = 0; i < len; i++) palette[i] = readVarInt();
            long[] data = readLongs(4096, bits);
            return Section.paletted(bits, palette, data);
        }
        long[] data = readLongs(4096, bits);
        return Section.global(bits, data);
    }

    private void skipBiomeContainer() {
        int bits = readUnsignedByte();
        if (bits == 0) {
            readVarInt();
            return;
        }
        if (bits <= 3) {
            int len = readVarInt();
            for (int i = 0; i < len; i++) readVarInt();
        }
        int perLong = 64 / bits;
        int longs = (64 + perLong - 1) / perLong;
        pos += longs * 8;
    }

    private long[] readLongs(int entries, int bits) {
        int perLong = 64 / bits;
        int n = (entries + perLong - 1) / perLong;
        long[] out = new long[n];
        for (int i = 0; i < n; i++) {
            long v = 0;
            for (int b = 0; b < 8; b++) v = (v << 8) | (buf[pos++] & 0xFFL);
            out[i] = v;
        }
        return out;
    }

    private int readUnsignedByte() {
        return buf[pos++] & 0xFF;
    }

    private int readShort() {
        int v = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
        pos += 2;
        return (short) v;
    }

    private int readVarInt() {
        int value = 0, shift = 0;
        byte b;
        do {
            b = buf[pos++];
            value |= (b & 0x7F) << shift;
            shift += 7;
            if (shift > 35) throw new IllegalStateException("VarInt too big");
        } while ((b & 0x80) != 0);
        return value;
    }
}
