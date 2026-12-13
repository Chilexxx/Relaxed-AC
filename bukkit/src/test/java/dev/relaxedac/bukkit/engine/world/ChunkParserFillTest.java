package dev.relaxedac.bukkit.engine.world;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ChunkParserFillTest {
    private static void varInt(ByteArrayOutputStream o, int v) {
        while ((v & ~0x7F) != 0) {
            o.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        o.write(v);
    }

    /** One section: uniform {@code state}, or (state < 0) a 4-bit palette of air and stone in a checkerboard. */
    private static void section(ByteArrayOutputStream o, int state) {
        o.write(0x10);
        o.write(0);
        o.write(0);
        o.write(0);
        if (state >= 0) {
            o.write(0);
            varInt(o, state);
        } else {
            o.write(4);
            varInt(o, 2);
            varInt(o, 0);
            varInt(o, 1);
            for (int i = 0; i < 256; i++) for (int b = 0; b < 8; b++) o.write(0x01); // every 4-bit entry alternates 0,1
        }
        o.write(1); // biomes: 1 bit, palette of 2, 1 long
        varInt(o, 2);
        varInt(o, 7);
        varInt(o, 9);
        for (int b = 0; b < 8; b++) o.write(0x55);
    }

    @Test
    void lowestSectionsBecomeSolidTheRestIsUntouched() {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        section(o, -1);
        section(o, 5);
        section(o, -1);
        section(o, 3);
        byte[] in = o.toByteArray();
        Section[] before = ChunkParser.parse(in, 4);

        byte[] out = ChunkParser.fillLowest(in, 0, in.length, 4, 2, 300);
        assertNotNull(out);
        Section[] after = ChunkParser.parse(out, 4);
        for (int i = 0; i < 2; i++) {
            for (int y = 0; y < 16; y += 5) assertEquals(300, after[i].get(3, y, 7), "section " + i);
        }
        for (int i = 2; i < 4; i++) {
            for (int x = 0; x < 16; x++) assertEquals(before[i].get(x, 9, 4), after[i].get(x, 9, 4), "section " + i);
        }
        // the untouched part is copied byte for byte (biomes included)
        int tail = out.length - (in.length - offsetOfSection(in, 2));
        assertArrayEquals(java.util.Arrays.copyOfRange(in, offsetOfSection(in, 2), in.length),
                java.util.Arrays.copyOfRange(out, tail, out.length));
    }

    @Test
    void brokenBufferIsLeftAlone() {
        assertNull(ChunkParser.fillLowest(new byte[]{0x10, 0}, 0, 2, 4, 2, 300));
    }

    private static int offsetOfSection(byte[] in, int n) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int[] kinds = {-1, 5};
        for (int i = 0; i < n; i++) section(o, kinds[i]);
        return o.size();
    }
}
