package me.storminjedi.glidescoreboard;

/**
 * Pure math for sub-tick race timing. Deliberately has NO Bukkit dependency so it can be
 * unit-tested on its own.
 *
 * Conventions
 *  - Times are measured in server ticks (1 tick = 50 ms) and stored/compared as whole
 *    microseconds (long).
 *  - A {@link Plane} is an axis-aligned rectangle lying on the face of a block. Its "course side"
 *    is the side the admin was standing on when the line was set (the INSIDE of the course).
 *    {@link Plane#side} is positive on the course side, negative/zero on the other side.
 */
public final class RaceTiming {

    public static final double MICROS_PER_TICK = 50_000.0;
    private static final double EPS = 1e-6;
    private static final long[] POW10 = {1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L};

    private RaceTiming() {}

    // ------------------------------------------------------------------------------------------
    // Plane
    // ------------------------------------------------------------------------------------------

    public static final class Plane {
        public final String world;
        /** 0 = X, 1 = Y, 2 = Z : the axis the plane is perpendicular to. */
        public final int axis;
        /** Coordinate of the plane along {@link #axis}. */
        public final double coord;
        /** +1 if the course side is the positive direction of the axis, -1 otherwise. */
        public final int sign;
        /** Centre of the rectangle (centre[axis] == coord). */
        public final double[] center;
        /** The rectangle extends this far from the centre along both other axes. */
        public final double halfSize;

        public Plane(String world, int axis, double coord, int sign, double[] center, double halfSize) {
            this.world = world;
            this.axis = axis;
            this.coord = coord;
            this.sign = sign >= 0 ? 1 : -1;
            this.center = center.clone();
            this.center[axis] = coord;
            this.halfSize = halfSize;
        }

        /**
         * Builds the plane for the face of block (bx,by,bz) whose outward normal is (nx,ny,nz).
         * The normal points toward the admin who looked at the face, i.e. into the course.
         */
        public static Plane fromBlockFace(String world, int bx, int by, int bz,
                                          int nx, int ny, int nz, double halfSize) {
            int[] b = {bx, by, bz};
            int[] n = {nx, ny, nz};
            int axis = -1;
            for (int i = 0; i < 3; i++) {
                if (n[i] != 0) { axis = i; break; }
            }
            if (axis < 0) throw new IllegalArgumentException("Face normal must be axis aligned");
            int sign = n[axis] > 0 ? 1 : -1;
            double coord = b[axis] + (sign > 0 ? 1 : 0);   // the FACE, not the block origin/centre
            double[] centre = {bx + 0.5, by + 0.5, bz + 0.5};
            return new Plane(world, axis, coord, sign, centre, halfSize);
        }

        /** Signed distance from the plane: > 0 on the course side. */
        public double side(double[] p) {
            return (p[axis] - coord) * sign;
        }

        /** Is the point inside the rectangle (ignoring the axis the plane is perpendicular to)? */
        public boolean contains(double[] p) {
            for (int i = 0; i < 3; i++) {
                if (i == axis) continue;
                if (Math.abs(p[i] - center[i]) > halfSize + EPS) return false;
            }
            return true;
        }
    }

    // ------------------------------------------------------------------------------------------
    // Crossing
    // ------------------------------------------------------------------------------------------

    /**
     * Finds where the straight segment p0 -> p1 crosses the plane.
     *
     * @param enteringCourse true  = look for a crossing from the non-course side INTO the course
     *                       false = look for a crossing from the course OUT of it
     * @return fraction t in [0,1] along the segment, or NaN if there was no crossing (or it was
     *         outside the rectangle).
     */
    public static double crossing(Plane plane, double[] p0, double[] p1, boolean enteringCourse) {
        double s0 = plane.side(p0);
        double s1 = plane.side(p1);
        boolean crossed = enteringCourse ? (s0 <= 0 && s1 > 0) : (s0 > 0 && s1 <= 0);
        if (!crossed) return Double.NaN;

        double t = s0 / (s0 - s1);
        if (t < 0) t = 0;
        if (t > 1) t = 1;
        double[] hit = {
                p0[0] + (p1[0] - p0[0]) * t,
                p0[1] + (p1[1] - p0[1]) * t,
                p0[2] + (p1[2] - p0[2]) * t
        };
        return plane.contains(hit) ? t : Double.NaN;
    }

    // ------------------------------------------------------------------------------------------
    // Time conversion / formatting. Everything here ROUNDS DOWN, never up.
    // ------------------------------------------------------------------------------------------

    /** Ticks -> whole microseconds, rounded down. (1e-3 absorbs floating point fuzz, i.e. 1 ns.) */
    public static long ticksToMicros(double ticks) {
        double micros = Math.floor(ticks * MICROS_PER_TICK + 1e-3);
        return micros < 0 ? 0 : (long) micros;
    }

    /** Drops every digit beyond {@code digits} decimal places of a second (rounds down). */
    public static long truncate(long micros, int digits) {
        long unit = POW10[6 - clampDigits(digits)];
        return (micros / unit) * unit;
    }

    /** Rounds down to a whole number of ticks. */
    public static long floorToTick(long micros) {
        long tick = (long) MICROS_PER_TICK;
        return (micros / tick) * tick;
    }

    /** Formats microseconds as seconds with exactly {@code digits} decimals, rounded DOWN. */
    public static String format(long micros, int digits) {
        digits = clampDigits(digits);
        long truncated = micros / POW10[6 - digits];
        if (digits == 0) return Long.toString(truncated);
        long divisor = POW10[digits];
        long whole = truncated / divisor;
        long frac = truncated % divisor;
        StringBuilder f = new StringBuilder(Long.toString(frac));
        while (f.length() < digits) f.insert(0, '0');
        return whole + "." + f;
    }

    public static int clampDigits(int digits) {
        return Math.max(0, Math.min(6, digits));
    }
}
