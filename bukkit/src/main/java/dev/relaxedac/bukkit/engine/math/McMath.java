package dev.relaxedac.bukkit.engine.math;

/**
 * Bit-exact ports of vanilla {@code Mth} helpers. Minecraft uses a 65536-entry sine table, so
 * movement math must use the same table to reproduce client results exactly.
 */
public final class McMath {
    private static final double SIN_SCALE = 10430.378350470453;
    private static final float[] SIN = new float[65536];
    public static final float DEG_TO_RAD = (float) (Math.PI / 180.0);

    static {
        for (int i = 0; i < SIN.length; i++) SIN[i] = (float) Math.sin(i / SIN_SCALE);
    }

    private McMath() {
    }

    public static float sin(double v) { return SIN[(int) ((long) (v * SIN_SCALE) & 65535L)]; }

    public static float cos(double v) { return SIN[(int) ((long) (v * SIN_SCALE + 16384.0) & 65535L)]; }

    public static float sqrt(float x) { return (float) Math.sqrt(x); }

    public static int floor(double v) { int i = (int) v; return v < i ? i - 1 : i; }

    public static long lfloor(double v) { long i = (long) v; return v < i ? i - 1L : i; }

    /** Mth.frac(double). */
    public static double frac(double v) { return v - lfloor(v); }

    public static int ceil(double v) { int i = (int) v; return v > i ? i + 1 : i; }

    public static double clamp(double v, double lo, double hi) { return v < lo ? lo : Math.min(v, hi); }

    public static float clamp(float v, float lo, float hi) { return v < lo ? lo : Math.min(v, hi); }

    public static boolean equal(double a, double b) { return Math.abs(b - a) < 1.0E-5F; }

    public static double lerp(double t, double a, double b) { return a + t * (b - a); }

    public static float wrapDegrees(float deg) {
        float r = deg % 360.0F;
        if (r >= 180.0F) r -= 360.0F;
        if (r < -180.0F) r += 360.0F;
        return r;
    }

    /** Vanilla {@code Entity.calculateViewVector}. */
    public static Vec3d viewVector(float xRot, float yRot) {
        float realX = xRot * DEG_TO_RAD;
        float realY = -yRot * DEG_TO_RAD;
        float yCos = cos(realY), ySin = sin(realY), xCos = cos(realX), xSin = sin(realX);
        return new Vec3d(ySin * xCos, -xSin, yCos * xCos);
    }

    /** Vanilla {@code Entity.getInputVector}: rotates local input by yaw and scales by speed. */
    public static Vec3d inputVector(double ix, double iy, double iz, float speed, float yRot) {
        double len = ix * ix + iy * iy + iz * iz;
        if (len < 1.0E-7) return Vec3d.ZERO;
        double mx = ix, my = iy, mz = iz;
        if (len > 1.0) {
            double l = Math.sqrt(len);
            if (l < 1.0E-5F) { mx = my = mz = 0; } else { mx /= l; my /= l; mz /= l; }
        }
        mx *= speed; my *= speed; mz *= speed;
        float sin = sin(yRot * DEG_TO_RAD);
        float cos = cos(yRot * DEG_TO_RAD);
        return new Vec3d(mx * cos - mz * sin, my, mz * cos + mx * sin);
    }

    public static float computeModifiedFriction(float friction, float modifier) {
        return clamp(1.0F - (1.0F - friction) * modifier, 0.0F, 1.0F);
    }
}
