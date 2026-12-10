package dev.relaxedac.bukkit.engine.math;

/** Immutable 3D vector mirroring vanilla {@code Vec3} arithmetic exactly (doubles, same op order). */
public record Vec3d(double x, double y, double z) {
    public static final Vec3d ZERO = new Vec3d(0, 0, 0);

    public Vec3d add(double ax, double ay, double az) { return new Vec3d(x + ax, y + ay, z + az); }
    public Vec3d add(Vec3d o) { return new Vec3d(x + o.x, y + o.y, z + o.z); }
    public Vec3d subtract(Vec3d o) { return new Vec3d(x - o.x, y - o.y, z - o.z); }
    public Vec3d subtract(double ax, double ay, double az) { return new Vec3d(x - ax, y - ay, z - az); }
    public Vec3d scale(double s) { return new Vec3d(x * s, y * s, z * s); }
    public Vec3d multiply(double mx, double my, double mz) { return new Vec3d(x * mx, y * my, z * mz); }
    public Vec3d multiply(Vec3d m) { return new Vec3d(x * m.x, y * m.y, z * m.z); }
    public Vec3d withX(double v) { return new Vec3d(v, y, z); }
    public Vec3d withY(double v) { return new Vec3d(x, v, z); }
    public Vec3d withZ(double v) { return new Vec3d(x, y, v); }
    public double lengthSqr() { return x * x + y * y + z * z; }
    public double length() { return Math.sqrt(lengthSqr()); }
    public double horizontalDistanceSqr() { return x * x + z * z; }
    public double horizontalDistance() { return Math.sqrt(x * x + z * z); }
    public double distanceToSqr(Vec3d o) { double dx = o.x - x, dy = o.y - y, dz = o.z - z; return dx * dx + dy * dy + dz * dz; }
    public double distanceTo(Vec3d o) { return Math.sqrt(distanceToSqr(o)); }
    public double dot(Vec3d o) { return x * o.x + y * o.y + z * o.z; }

    public Vec3d normalize() {
        double len = Math.sqrt(x * x + y * y + z * z);
        return len < 1.0E-5F ? ZERO : new Vec3d(x / len, y / len, z / len);
    }

    public double get(int axis) { return axis == 0 ? x : axis == 1 ? y : z; }

    public Vec3d with(int axis, double v) {
        return axis == 0 ? new Vec3d(v, y, z) : axis == 1 ? new Vec3d(x, v, z) : new Vec3d(x, y, v);
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.ROOT, "(%.5f, %.5f, %.5f)", x, y, z);
    }
}
