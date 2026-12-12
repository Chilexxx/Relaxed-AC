package dev.relaxedac.bukkit.check.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BedrockAimTest {
    @Test
    void crosshairPlayerBridgingByHand() {
        BedrockAim a = new BedrockAim();
        for (int i = 0; i < 300; i++) {
            a.click(0.05);
            assertFalse(a.side(i % 9 == 0 ? 0.5 : 0.1, 5, false, i * 5)); // now and then one beside it
            assertFalse(a.side(0.9, 40, true, i * 5)); // the game's own placing in front of the feet
        }
    }

    @Test
    void touchScreenTapsAnywhere() {
        BedrockAim a = new BedrockAim();
        for (int i = 0; i < 300; i++) {
            a.click(i % 3 == 0 ? 0.1 : 1.5);
            assertFalse(a.side(1.5, 45, false, i * 5));
        }
    }

    @Test
    void scaffold() {
        BedrockAim a = new BedrockAim();
        for (int i = 0; i < 12; i++) a.click(0.02);
        int flags = 0;
        for (int i = 0; i < 20; i++) if (a.side(0.53, 8, false, i * 6)) flags++;
        assertTrue(flags >= 10, flags + " flags");
        BedrockAim never = new BedrockAim(); // never aimed at anything, but places behind its back
        flags = 0;
        for (int i = 0; i < 20; i++) if (never.side(0.9, 100, false, i * 6)) flags++;
        assertTrue(flags >= 10, flags + " flags");
    }

    @Test
    void scaffoldRightAfterJoining() {
        BedrockAim mouse = new BedrockAim(), touch = new BedrockAim(), byHand = new BedrockAim();
        mouse.pointer = byHand.pointer = true;
        int flags = 0;
        for (int i = 0; i < 20; i++) {
            if (mouse.side(0.53, 8, false, i * 6)) flags++;
            assertFalse(touch.side(0.53, 8, false, i * 6));
            assertFalse(byHand.side(i % 5 == 0 ? 0.5 : 0.1, 5, false, i * 6));
        }
        assertTrue(flags >= 10, flags + " flags");
    }

    @Test
    void hitsBehindTheBack() {
        BedrockAim touch = new BedrockAim(), aura = new BedrockAim(), mouse = new BedrockAim();
        int flags = 0;
        for (int i = 0; i < 30; i++) mouse.click(0.05);
        for (int i = 0; i < 200; i++) {
            assertFalse(touch.hit(i % 60, i * 8)); // taps mobs all over the screen
            assertFalse(mouse.hit(i % 10 == 0 ? 30 : 5, i * 8)); // a mob ran past now and then
            if (aura.hit(i * 37 % 180, i * 9)) flags++;
        }
        assertTrue(flags > 20, flags + " flags");
    }
}
