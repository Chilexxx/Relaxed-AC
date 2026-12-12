package dev.relaxedac.common.style;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PlainReasonTest {
    @Test
    void neverShowsStatistics() {
        assertFalse(PlainReason.of("cortex", "Aim", "p=5e-07 conf=0.95 | strongest aim.offgrid").contains("p="));
        assertFalse(PlainReason.of("something", "New", "p=5e-07 x").contains("p="));
        assertEquals("Opened two doors", PlainReason.of("something", "New", "opened two doors"));
    }
}
