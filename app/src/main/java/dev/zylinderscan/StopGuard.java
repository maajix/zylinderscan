package dev.zylinderscan;

/**
 * The shutter during a recording. Testers tapped it mid-sweep as if it took a photo, and the scan ended at 28 to 43
 * degrees instead of 60 (three demo-lock scans). Once both sides are far enough for an analysis
 * (SweepTracker.ANALYSE_FRACTION) a tap stops at once; before that the first tap only warns and a second tap within
 * CONFIRM_MS stops.
 */
final class StopGuard {
    static final long CONFIRM_MS = 3000;

    enum Action { STOP, WARN }

    private static final long NONE = Long.MIN_VALUE;
    private long warnedAt = NONE;

    /** left, right: 0..1 of each side's swing (SweepTracker.left/right). */
    Action tap(long nowMs, double left, double right) {
        boolean enough = left >= SweepTracker.ANALYSE_FRACTION && right >= SweepTracker.ANALYSE_FRACTION;
        if (enough || warning(nowMs)) {
            warnedAt = NONE;
            return Action.STOP;
        }
        warnedAt = nowMs;
        return Action.WARN;
    }

    /** The warning after a first tap is still shown (a second tap now stops). */
    boolean warning(long nowMs) {
        return warnedAt != NONE && nowMs - warnedAt <= CONFIRM_MS;
    }

    void reset() {
        warnedAt = NONE;
    }
}
