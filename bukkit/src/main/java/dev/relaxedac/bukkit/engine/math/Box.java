package dev.relaxedac.bukkit.engine.math;

/** Immutable axis-aligned bounding box mirroring vanilla {@code AABB}. */
public record Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {

    public static Box of(double x1, double y1, double z1, double x2, double y2, double z2) {
        return new Box(Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2), Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2));
    }

    /** Player-style box: feet position, width and height. */
    public static Box entity(double x, double y, double z, double width, double height) {
        double hw = width / 2.0;
        return new Box(x - hw, y, z - hw, x + hw, y + height, z + hw);
    }

    public Box move(double dx, double dy, double dz) {
        return new Box(minX + dx, minY + dy, minZ + dz, maxX + dx, maxY + dy, maxZ + dz);
    }

    public Box move(Vec3d v) { return move(v.x(), v.y(), v.z()); }

    public Box inflate(double x, double y, double z) {
        return new Box(minX - x, minY - y, minZ - z, maxX + x, maxY + y, maxZ + z);
    }

    public Box inflate(double v) { return inflate(v, v, v); }

    public Box deflate(double v) { return inflate(-v, -v, -v); }

    public Box expandTowards(double x, double y, double z) {
        double nMinX = minX, nMinY = minY, nMinZ = minZ, nMaxX = maxX, nMaxY = maxY, nMaxZ = maxZ;
        if (x < 0) nMinX += x; else if (x > 0) nMaxX += x;
        if (y < 0) nMinY += y; else if (y > 0) nMaxY += y;
        if (z < 0) nMinZ += z; else if (z > 0) nMaxZ += z;
        return new Box(nMinX, nMinY, nMinZ, nMaxX, nMaxY, nMaxZ);
    }

    public Box expandTowards(Vec3d v) { return expandTowards(v.x(), v.y(), v.z()); }

    public Box union(Box o) {
        return new Box(Math.min(minX, o.minX), Math.min(minY, o.minY), Math.min(minZ, o.minZ),
                Math.max(maxX, o.maxX), Math.max(maxY, o.maxY), Math.max(maxZ, o.maxZ));
    }

    public boolean intersects(Box o) {
        return minX < o.maxX && maxX > o.minX && minY < o.maxY && maxY > o.minY && minZ < o.maxZ && maxZ > o.minZ;
    }

    public boolean intersects(double x1, double y1, double z1, double x2, double y2, double z2) {
        return minX < x2 && maxX > x1 && minY < y2 && maxY > y1 && minZ < z2 && maxZ > z1;
    }

    public boolean contains(double x, double y, double z) {
        return x >= minX && x < maxX && y >= minY && y < maxY && z >= minZ && z < maxZ;
    }

    public double min(int axis) { return axis == 0 ? minX : axis == 1 ? minY : minZ; }

    public double max(int axis) { return axis == 0 ? maxX : axis == 1 ? maxY : maxZ; }

    public double centerX() { return (minX + maxX) * 0.5; }
    public double centerY() { return (minY + maxY) * 0.5; }
    public double centerZ() { return (minZ + maxZ) * 0.5; }
    public double width() { return maxX - minX; }
    public double height() { return maxY - minY; }

    /** Squared distance from a point to the closest point of this box (0 when inside). */
    public double distanceToSqr(double x, double y, double z) {
        double dx = Math.max(Math.max(minX - x, x - maxX), 0);
        double dy = Math.max(Math.max(minY - y, y - maxY), 0);
        double dz = Math.max(Math.max(minZ - z, z - maxZ), 0);
        return dx * dx + dy * dy + dz * dz;
    }

    /**
     * Ray intersection (slab method). Returns the entry distance along the normalized direction,
     * 0 if the origin is inside, or -1 when the ray misses within maxDist.
     */
    public double rayIntersect(double ox, double oy, double oz, double dx, double dy, double dz, double maxDist) {
        double tMin = 0, tMax = maxDist;
        double[] o = {ox, oy, oz}, d = {dx, dy, dz};
        for (int a = 0; a < 3; a++) {
            double lo = min(a), hi = max(a);
            if (Math.abs(d[a]) < 1e-12) {
                if (o[a] < lo || o[a] > hi) return -1;
            } else {
                double inv = 1.0 / d[a];
                double t1 = (lo - o[a]) * inv, t2 = (hi - o[a]) * inv;
                if (t1 > t2) { double t = t1; t1 = t2; t2 = t; }
                tMin = Math.max(tMin, t1);
                tMax = Math.min(tMax, t2);
                if (tMin > tMax) return -1;
            }
        }
        return tMin;
    }
}
