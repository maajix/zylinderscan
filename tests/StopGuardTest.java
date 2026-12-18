package dev.zylinderscan;

/** StopGuard: an early shutter tap warns, a second one within 3 s stops, a tap after enough swing stops at once. */
public final class StopGuardTest {
    public static void main(String[] args) {
        StopGuard g = new StopGuard();
        check(g.tap(1000, 0.5, 0.2) == StopGuard.Action.WARN, "first early tap warns");
        check(g.warning(2000), "warning shown");
        check(g.tap(3500, 0.5, 0.2) == StopGuard.Action.STOP, "second tap within 3 s stops");
        check(!g.warning(3600), "no warning after the stop");

        g.reset();
        check(g.tap(10_000, 0.6, 0.6) == StopGuard.Action.WARN, "tap warns again");
        check(!g.warning(13_100), "warning gone after 3 s");
        check(g.tap(13_100, 0.6, 0.6) == StopGuard.Action.WARN, "tap after the window warns, does not stop");

        g.reset();
        double enough = SweepTracker.ANALYSE_FRACTION;
        check(g.tap(20_000, enough, 1.0) == StopGuard.Action.STOP, "both sides at 50 degrees: stops at once");
        check(g.tap(30_000, 1.0, enough - 0.01) == StopGuard.Action.WARN, "one side short: warns");
        System.out.println("Stop guard checks passed.");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
