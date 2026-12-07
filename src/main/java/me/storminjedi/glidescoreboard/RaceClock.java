package me.storminjedi.glidescoreboard;

import me.storminjedi.glidescoreboard.RaceTiming.Plane;

/**
 * Per-player timing state. Bukkit-free so it can be tested on its own.
 *
 * The light blocks decide WHETHER a player is racing (light 0 tags them, light 15 ends the run).
 * This class only refines WHEN the run started and finished, using the start/finish planes:
 *
 *   start time  = the first time, after being tagged, the player crossed the start plane
 *   finish time = the last time the player crossed the finish plane before touching light 15
 *
 * If a plane crossing is never detected (e.g. the player passed outside the plane's rectangle) the
 * run still counts: that end falls back to the tick of the light block touch.
 *
 * Every sample is labelled with a whole tick number (never wall-clock milliseconds), and the exact
 * crossing moment is found by linear interpolation between the two surrounding tick samples.
 */
public final class RaceClock {

    private final boolean planeMode;
    private final long tagTick;

    private boolean startCrossed;
    private double startTick;
    private boolean finishCrossed;
    private double finishTick;
    private boolean finished;

    private final double[] lastPos = new double[3];
    private long lastLabel;

    /**
     * @param planeMode   true when both start and finish planes exist for the world. If false the
     *                    clock times from light block 0 to light block 15, in whole ticks.
     * @param from        position the player was at just before this first sample
     * @param currentTick the server tick counter right now (the tick light block 0 was touched)
     */
    public RaceClock(boolean planeMode, double[] from, long currentTick) {
        this.planeMode = planeMode;
        this.tagTick = currentTick;
        System.arraycopy(from, 0, lastPos, 0, 3);
        this.lastLabel = currentTick - 1;
        if (!planeMode) {
            startCrossed = true;
            startTick = currentTick;
        }
    }

    /**
     * Feed one movement update.
     *
     * @param from        where this movement started (event.getFrom())
     * @param to          where it ended (event.getTo())
     * @param currentTick server tick counter now
     */
    public void sample(double[] from, double[] to, long currentTick, Plane start, Plane finish) {
        if (from[0] == to[0] && from[1] == to[1] && from[2] == to[2]) {
            return; // rotation-only packet: not a position sample
        }

        // One sample per movement packet. If several packets land in the same server tick (server
        // lag), each still advances time by one tick, because a gliding client sends exactly one
        // position packet per client tick.
        long label = Math.max(currentTick, lastLabel + 1);

        // If the player was teleported / rubber-banded, `from` isn't where we last saw them. Don't
        // interpolate across the jump; treat `from` as the previous tick.
        long fromLabel = close(lastPos, from) ? lastLabel : label - 1;
        double span = label - fromLabel;

        if (planeMode && start != null && finish != null) {
            if (!startCrossed) {
                double t = RaceTiming.crossing(start, from, to, true);
                if (!Double.isNaN(t)) {
                    startCrossed = true;
                    startTick = fromLabel + t * span;
                }
            }
            // Every exit crossing overwrites the previous one, so the time used is the LAST crossing
            // before the finishing light block is touched (a plane clipping elsewhere can't matter).
            double tOut = RaceTiming.crossing(finish, from, to, false);
            if (!Double.isNaN(tOut)) {
                finishCrossed = true;
                finishTick = fromLabel + tOut * span;
            }
        }

        System.arraycopy(to, 0, lastPos, 0, 3);
        lastLabel = label;
    }

    /** Called when the finishing light block is touched. Always succeeds. */
    public void finish(long currentTick) {
        if (!startCrossed) {
            startTick = tagTick;
        }
        if (!finishCrossed) {
            finishTick = nowLabel(currentTick);
        }
        finished = true;
    }

    /** True if, in plane mode, either end had to fall back to its light block tick. */
    public boolean usedLightBlockFallback() {
        return planeMode && finished && !(startCrossed && finishCrossed);
    }

    /** Exact elapsed ticks (fractional). Call after finish(). */
    public double elapsedTicks() {
        return Math.max(0.0, finishTick - startTick);
    }

    /** Elapsed microseconds for the live scoreboard: 0 until the start plane has been crossed. */
    public long liveMicros(long currentTick) {
        if (!startCrossed) return 0L;
        return RaceTiming.ticksToMicros(nowLabel(currentTick) - startTick);
    }

    public boolean hasCrossedStart() { return startCrossed; }

    private double nowLabel(long currentTick) {
        return Math.max(currentTick, lastLabel);
    }

    private static boolean close(double[] a, double[] b) {
        double dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
        return dx * dx + dy * dy + dz * dz < 1e-8;
    }
}
