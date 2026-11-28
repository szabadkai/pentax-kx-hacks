package com.nikonhacker.emu;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Runs a MasterClock's schedule: MasterClock.run() line for line, plus two things the harness needs.
 *  - It can start at any step of the schedule (startIndex), so a save-state resumes exactly where the
 *    snapshot was taken (MasterClock.run() always starts at step 0 of its schedule).
 *  - After each schedule step, if armed, it calls a hook with the index of the next step. KxState saves
 *    there: between steps nothing is half-done.
 * The schedule itself (entries, steps, thresholds) is still built by MasterClock.prepareSchedule(), and the
 * clockables still add/remove themselves through MasterClock; this class only replaces the loop.
 * Lives in com.nikonhacker.emu for the package-private schedule classes.
 */
public final class KxClock implements Runnable {
    public interface StepHook { void afterStep(KxClock clock, int nextIndex); }
    /** Called after a step when armed (both only touched from the clock thread or before it starts). */
    public static StepHook hook;
    public static boolean armed;

    public final MasterClock mc;
    public int startIndex;
    public volatile boolean finished;

    static final VarHandle STEPS, ENTRIES, RESCHED, RUNNING, TOTAL, TICK, HANDLERS;
    static final Method PREPARE, DISABLE, ALL_DISABLED;
    static {
        try {
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(MasterClock.class, MethodHandles.lookup());
            STEPS = l.findVarHandle(MasterClock.class, "steps", List.class);
            ENTRIES = l.findVarHandle(MasterClock.class, "entries", List.class);
            RESCHED = l.findVarHandle(MasterClock.class, "rescheduleRequested", boolean.class);
            RUNNING = l.findVarHandle(MasterClock.class, "running", boolean.class);
            TOTAL = l.findVarHandle(MasterClock.class, "totalElapsedTimePs", long.class);
            TICK = l.findVarHandle(MasterClock.class, "masterClockTickDurationPs", long.class);
            HANDLERS = l.findVarHandle(MasterClock.class, "clockableCallbackHandlers", ClockableCallbackHandler[].class);
            PREPARE = MasterClock.class.getDeclaredMethod("prepareSchedule"); PREPARE.setAccessible(true);
            DISABLE = MasterClock.class.getDeclaredMethod("disableEntry", MasterClock.ClockableEntry.class); DISABLE.setAccessible(true);
            ALL_DISABLED = MasterClock.class.getDeclaredMethod("allEntriesDisabled"); ALL_DISABLED.setAccessible(true);
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }

    public KxClock(MasterClock mc) { this.mc = mc; }

    /** Like MasterClock.start(): sets running and runs the loop in a new thread. */
    public Thread start() {
        RUNNING.setVolatile(mc, true);
        Thread t = new Thread(this, "KxClock");
        t.start();
        return t;
    }

    static Object call(Method m, Object o, Object... a) {
        try { return m.invoke(o, a); } catch (Exception e) { throw new RuntimeException(e); }
    }

    @SuppressWarnings("unchecked")
    public void run() {
        final MasterClock mc = this.mc;
        List<MasterClock.ClockableEntry> entriesToDisable = new ArrayList<>();
        int stepNumber = 0;
        try {
            while ((boolean) RUNNING.getVolatile(mc)) {
                if ((boolean) RESCHED.get(mc)) call(PREPARE, mc);
                List<MasterClock.ClockExecutionStep> steps = (List<MasterClock.ClockExecutionStep>) STEPS.get(mc);
                stepNumber = startIndex;
                startIndex = 0;
                for (; stepNumber < steps.size(); stepNumber++) {
                    MasterClock.ClockExecutionStep step = steps.get(stepNumber);
                    List<MasterClock.ClockableEntry> es = step.entriesToRunAtThisStep;
                    for (int i = 0, n = es.size(); i < n; i++) {
                        MasterClock.ClockableEntry currentEntry = es.get(i);
                        if (currentEntry.enabled && !currentEntry.isFrequencyZero) {
                            try {
                                Object result = currentEntry.clockable.onClockTick();
                                if (result != null) {
                                    entriesToDisable.add(currentEntry);
                                    if (currentEntry.clockableCallbackHandlerChip >= 0)
                                        ((ClockableCallbackHandler[]) HANDLERS.get(mc))[currentEntry.clockableCallbackHandlerChip].onNormalExit(result);
                                }
                            } catch (Exception e) {
                                entriesToDisable.add(currentEntry);
                                if (currentEntry.clockableCallbackHandlerChip >= 0)
                                    ((ClockableCallbackHandler[]) HANDLERS.get(mc))[currentEntry.clockableCallbackHandlerChip].onException(e);
                            }
                        }
                    }
                    if (!entriesToDisable.isEmpty()) {
                        if (armed) {   // a save requested at the stopping instruction: state as if this step completed normally
                            TOTAL.set(mc, (long) TOTAL.get(mc) + step.stepDurationPs);
                            hook.afterStep(this, stepNumber + 1 < steps.size() ? stepNumber + 1 : 0);
                            TOTAL.set(mc, (long) TOTAL.get(mc) - step.stepDurationPs);
                        }
                        for (MasterClock.ClockableEntry e : entriesToDisable) call(DISABLE, mc, e);
                        entriesToDisable.clear();
                        if ((boolean) call(ALL_DISABLED, mc)) {
                            RUNNING.setVolatile(mc, false);
                            break;
                        }
                    }
                    TOTAL.set(mc, (long) TOTAL.get(mc) + step.stepDurationPs);
                    if (armed) hook.afterStep(this, stepNumber + 1 < steps.size() ? stepNumber + 1 : 0);
                    if ((boolean) RESCHED.get(mc)) break;
                }
            }
            Collections.rotate((List<?>) STEPS.get(mc), -1 - stepNumber);
        } finally {
            finished = true;
        }
    }

    // ---- schedule access for save-states ---------------------------------------------------------
    /** Schedule snapshot: entries (clockable, chip, enabled, isFrequencyZero, isPrecise, counterValue,
     *  counterThreshold), steps (duration, entry indices), the reschedule flag, tick and elapsed time. */
    public static final class Schedule {
        public List<Clockable> clockables = new ArrayList<>();
        public List<int[]> entryInts = new ArrayList<>();       // chip, enabled, freqZero, precise, counterValue, counterThreshold
        public List<long[]> steps = new ArrayList<>();          // duration, then entry indices
        public boolean reschedule;
        public long tickPs, totalPs;
    }

    @SuppressWarnings("unchecked")
    public static Schedule capture(MasterClock mc) {
        Schedule s = new Schedule();
        List<MasterClock.ClockableEntry> entries = (List<MasterClock.ClockableEntry>) ENTRIES.get(mc);
        for (MasterClock.ClockableEntry e : entries) {
            s.clockables.add(e.clockable);
            s.entryInts.add(new int[]{e.clockableCallbackHandlerChip, e.enabled ? 1 : 0, e.isFrequencyZero ? 1 : 0, e.isPrecise ? 1 : 0, e.counterValue, e.counterThreshold});
        }
        s.reschedule = (boolean) RESCHED.get(mc);
        List<MasterClock.ClockExecutionStep> steps = (List<MasterClock.ClockExecutionStep>) STEPS.get(mc);
        if (steps != null && !s.reschedule) for (MasterClock.ClockExecutionStep st : steps) {
            long[] r = new long[1 + st.entriesToRunAtThisStep.size()];
            r[0] = st.stepDurationPs;
            for (int i = 0; i < st.entriesToRunAtThisStep.size(); i++) {
                int idx = entries.indexOf(st.entriesToRunAtThisStep.get(i));
                if (idx < 0) throw new IllegalStateException("schedule step holds a removed clock entry: " + st.entriesToRunAtThisStep.get(i));
                r[1 + i] = idx;
            }
            s.steps.add(r);
        }
        s.tickPs = (long) TICK.get(mc);
        s.totalPs = (long) TOTAL.get(mc);
        return s;
    }

    @SuppressWarnings("unchecked")
    public static void restore(MasterClock mc, Schedule s) {
        List<MasterClock.ClockableEntry> entries = (List<MasterClock.ClockableEntry>) ENTRIES.get(mc);
        entries.clear();
        List<MasterClock.ClockableEntry> made = new ArrayList<>();
        for (int i = 0; i < s.clockables.size(); i++) {
            int[] v = s.entryInts.get(i);
            MasterClock.ClockableEntry e = new MasterClock.ClockableEntry(s.clockables.get(i), v[0], v[1] != 0, v[3] != 0);
            e.isFrequencyZero = v[2] != 0; e.counterValue = v[4]; e.counterThreshold = v[5];
            made.add(e);
        }
        entries.addAll(made);
        List<MasterClock.ClockExecutionStep> steps = new ArrayList<>();
        for (long[] r : s.steps) {
            MasterClock.ClockExecutionStep st = new MasterClock.ClockExecutionStep();
            st.stepDurationPs = r[0];
            for (int i = 1; i < r.length; i++) st.entriesToRunAtThisStep.add(made.get((int) r[i]));
            steps.add(st);
        }
        STEPS.set(mc, s.steps.isEmpty() ? null : steps);
        RESCHED.set(mc, s.reschedule || s.steps.isEmpty());
        TICK.set(mc, s.tickPs);
        TOTAL.set(mc, s.totalPs);
    }

    public static String describe(MasterClock mc) {
        Schedule s = capture(mc);
        StringBuilder b = new StringBuilder("MasterClock: tick=" + s.tickPs + "ps, " + s.steps.size() + " steps, entries:");
        for (int i = 0; i < s.clockables.size(); i++) b.append("\n  [").append(i).append("] ").append(s.clockables.get(i)).append(" threshold=").append(s.entryInts.get(i)[5]).append(s.entryInts.get(i)[1] != 0 ? "" : " (disabled)");
        return b.toString();
    }
}
