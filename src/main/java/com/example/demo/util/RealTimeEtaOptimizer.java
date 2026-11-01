package com.example.demo.util;

import com.example.demo.model.Appointment;
import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Real-time "elastic window" re-scheduler driven by patients' reported ETAs.
 *
 * <h2>Problem</h2>
 * Given the appointments of one doctor inside a time window and each patient's estimated arrival,
 * find a new sequence that minimises a weighted cost (doctor idle time, patient waiting, deviation
 * from the original slot) subject to <b>hard constraints</b>:
 * <ol>
 *   <li>A punctual or early patient never starts after their original start time.</li>
 *   <li>A patient never starts before they have arrived ({@code start >= eta}).</li>
 *   <li>The doctor treats one patient at a time, and nothing may run past {@code hardBoundary}
 *       (the next appointment outside the window).</li>
 *   <li>A late patient who cannot be placed without violating 1-3 overflows to the waitlist.</li>
 * </ol>
 * This is single-machine scheduling with release dates and deadlines
 * ({@code 1 | r_j, d_j | sum w_j C_j}), which is strongly NP-hard - so an exact answer requires search.
 *
 * <h2>Algorithm: exact Branch &amp; Bound with an admissible lower bound</h2>
 * Depth-first search over "which patient goes next / who overflows". A branch is pruned when
 * {@code costSoFar + lowerBound(remaining) >= bestCost}. The lower bound is <i>admissible</i>
 * (never over-estimates), therefore pruning never discards the optimum:
 * <ul>
 *   <li>A late patient with delay {@code d} either starts at least {@code d} minutes after their
 *       original slot (cost &ge; {@code d * (1 + 1/(d+1))}) or overflows (cost
 *       {@code 5000 + 10d}); the bound takes the smaller of the two.</li>
 *   <li>A punctual/early patient can at best earn the early-fill bonus, i.e. cost &ge; {@code -5}.</li>
 * </ul>
 * Note: because the cost model contains <b>negative</b> terms (bonuses), the classic
 * "{@code costSoFar >= best}" test is <b>not</b> a valid bound on its own - a branch that looks
 * expensive can still become cheaper. Including the negative part in the bound restores exactness.
 *
 * <h2>Guarantees and production safety</h2>
 * <ul>
 *   <li><b>Thread-safe:</b> all search state lives in a per-call {@code SearchContext}; a single
 *       optimizer instance can serve every doctor concurrently.</li>
 *   <li><b>Bounded latency:</b> windows larger than {@link #MAX_EXACT_WINDOW_SIZE}, or searches that
 *       exhaust the node budget, fall back to an O(n^2) greedy that obeys the same hard
 *       constraints (anytime behaviour: the best exact solution found so far is preferred).</li>
 *   <li><b>Deterministic:</b> candidates are explored in original-start order; ties keep the first
 *       optimum found.</li>
 * </ul>
 */
public class RealTimeEtaOptimizer {

    /** Largest window solved exactly (n! worst case is bounded by pruning + node budget). */
    public static final int MAX_EXACT_WINDOW_SIZE = 12;
    /** Maximum search nodes per call before switching to the best-so-far / greedy answer. */
    public static final long DEFAULT_NODE_BUDGET = 2_000_000L;

    // ---- Cost model (tunable business weights) -------------------------------------------
    static final double DOCTOR_IDLE_COST_PER_MINUTE = 120.0;
    static final double PATIENT_WAIT_COST_PER_MINUTE = 2.0;
    static final double EARLY_FILL_BONUS = 5.0;
    static final double ON_TIME_BONUS = 0.5;
    static final double OVERFLOW_BASE_PENALTY = 5000.0;
    static final double OVERFLOW_PENALTY_PER_DELAY_MINUTE = 10.0;

    /** Immutable view of one patient in the window. */
    public record PatientNode(
            Appointment appointment,
            LocalDateTime originalStart,
            LocalDateTime originalEnd,
            long durationMinutes,
            LocalDateTime eta,
            long delayMinutes,
            boolean isLate
    ) {
        /** Admissible lower bound on the cost this patient can contribute (see class Javadoc). */
        double costLowerBound() {
            if (!isLate) {
                return -EARLY_FILL_BONUS;
            }
            double minShiftCost = delayMinutes * (1.0 + 1.0 / (delayMinutes + 1.0));
            return Math.min(minShiftCost, overflowPenalty());
        }

        double overflowPenalty() {
            return OVERFLOW_BASE_PENALTY + delayMinutes * OVERFLOW_PENALTY_PER_DELAY_MINUTE;
        }
    }

    /** One line of the resulting plan. {@code newStart/newEnd} are null when moved to the waitlist. */
    public record RescheduledSlot(
            Appointment appointment,
            @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm") LocalDateTime oldStart,
            @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm") LocalDateTime oldEnd,
            @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm") LocalDateTime newStart,
            @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm") LocalDateTime newEnd,
            long delayMinutes,
            boolean wasMovedToWaitlist
    ) {
        public boolean isChanged() {
            return wasMovedToWaitlist || !oldStart.equals(newStart) || !oldEnd.equals(newEnd);
        }
    }

    /** A feasible placement of a candidate at the current cursor. */
    private record Placement(LocalDateTime start, LocalDateTime end, double cost) {}

    private final long nodeBudget;

    public RealTimeEtaOptimizer() {
        this(DEFAULT_NODE_BUDGET);
    }

    public RealTimeEtaOptimizer(long nodeBudget) {
        if (nodeBudget <= 0) {
            throw new IllegalArgumentException("nodeBudget must be positive");
        }
        this.nodeBudget = nodeBudget;
    }

    /**
     * Computes the optimal plan for the given window.
     *
     * @param windowAppointments    appointments of a single doctor (any order)
     * @param reportedEtas          appointmentId -> ETA (may be null / partial)
     * @param windowHardEndBoundary nothing may end after this instant (null = unbounded)
     * @return one {@link RescheduledSlot} per appointment, in execution order (waitlisted last-seen order)
     */
    public List<RescheduledSlot> optimizeWindow(
            List<Appointment> windowAppointments,
            Map<Long, LocalDateTime> reportedEtas,
            LocalDateTime windowHardEndBoundary) {

        if (windowAppointments == null || windowAppointments.isEmpty()) {
            return List.of();
        }

        List<PatientNode> nodes = buildNodes(windowAppointments, reportedEtas);
        LocalDateTime windowStart = nodes.get(0).originalStart();

        if (nodes.size() > MAX_EXACT_WINDOW_SIZE) {
            return greedy(nodes, windowStart, windowHardEndBoundary);
        }

        SearchContext ctx = new SearchContext(nodes, windowHardEndBoundary, nodeBudget);
        ctx.search(new ArrayList<>(), windowStart, 0.0);

        if (ctx.bestSchedule != null) {
            return List.copyOf(ctx.bestSchedule);
        }
        return greedy(nodes, windowStart, windowHardEndBoundary);
    }

    // ------------------------------------------------------------------ preparation

    private static List<PatientNode> buildNodes(List<Appointment> apps, Map<Long, LocalDateTime> reportedEtas) {
        for (Appointment app : apps) {
            if (app.getStartTime() == null || app.getEndTime() == null) {
                throw new IllegalArgumentException("Appointment " + app.getId() + " has no start/end time");
            }
            // Freeze the original slot the first time the appointment is ever optimised.
            if (app.getOriginalStartTime() == null) app.setOriginalStartTime(app.getStartTime());
            if (app.getOriginalEndTime() == null) app.setOriginalEndTime(app.getEndTime());
            if (reportedEtas != null && app.getId() != null && reportedEtas.containsKey(app.getId())) {
                app.setReportedEta(reportedEtas.get(app.getId()));
            }
        }

        List<Appointment> sorted = new ArrayList<>(apps);
        sorted.sort(Comparator.comparing(Appointment::getOriginalStartTime)
                .thenComparing(Appointment::getId, Comparator.nullsLast(Comparator.naturalOrder())));

        List<PatientNode> nodes = new ArrayList<>(sorted.size());
        for (Appointment app : sorted) {
            LocalDateTime origStart = app.getOriginalStartTime();
            LocalDateTime origEnd = app.getOriginalEndTime();
            long duration = Math.max(1, Duration.between(origStart, origEnd).toMinutes());

            // ETA priority: current report -> previously stored report -> original slot (assume on time).
            LocalDateTime eta = app.getReportedEta() != null ? app.getReportedEta() : origStart;

            long delay = Math.max(0, Duration.between(origStart, eta).toMinutes());
            boolean isLate = eta.isAfter(origStart);
            nodes.add(new PatientNode(app, origStart, origEnd, duration, eta, delay, isLate));
        }
        return nodes;
    }

    // ------------------------------------------------------------------ shared rules

    /**
     * Evaluates placing {@code candidate} next, with the doctor free from {@code cursor}.
     * Returns null when a hard constraint would be violated.
     */
    private static Placement evaluate(List<PatientNode> nodes, boolean[] used, int i,
                                      LocalDateTime cursor, LocalDateTime hardBoundary) {
        PatientNode candidate = nodes.get(i);
        LocalDateTime start = cursor.isAfter(candidate.eta()) ? cursor : candidate.eta();
        LocalDateTime end = start.plusMinutes(candidate.durationMinutes());

        // (1) Punctual / early patients are never delayed.
        if (!candidate.isLate() && start.isAfter(candidate.originalStart())) {
            return null;
        }
        // (3) Nobody may overrun an unscheduled punctual patient's original start...
        for (int j = 0; j < nodes.size(); j++) {
            if (j != i && !used[j] && !nodes.get(j).isLate() && end.isAfter(nodes.get(j).originalStart())) {
                return null;
            }
        }
        // ...nor the window's hard boundary.
        if (hardBoundary != null && end.isAfter(hardBoundary)) {
            return null;
        }

        double cost = Math.max(0, Duration.between(cursor, start).toMinutes()) * DOCTOR_IDLE_COST_PER_MINUTE;
        cost += Math.max(0, Duration.between(candidate.eta(), start).toMinutes()) * PATIENT_WAIT_COST_PER_MINUTE;
        if (candidate.isLate()) {
            long shift = Math.abs(Duration.between(candidate.originalStart(), start).toMinutes());
            cost += shift * (1.0 + 1.0 / (candidate.delayMinutes() + 1.0));
        } else if (start.isBefore(candidate.originalStart())) {
            cost -= EARLY_FILL_BONUS;     // an early patient filled a gap
        } else {
            cost -= ON_TIME_BONUS;        // exactly on time
        }
        return new Placement(start, end, cost);
    }

    /** True if the cursor already passed an unscheduled punctual patient's start (dead branch). */
    private static boolean missedPunctual(List<PatientNode> nodes, boolean[] used, LocalDateTime cursor) {
        for (int j = 0; j < nodes.size(); j++) {
            if (!used[j] && !nodes.get(j).isLate() && cursor.isAfter(nodes.get(j).originalStart())) {
                return true;
            }
        }
        return false;
    }

    private static RescheduledSlot placed(PatientNode n, Placement p) {
        return new RescheduledSlot(n.appointment(), n.originalStart(), n.originalEnd(),
                p.start(), p.end(), n.delayMinutes(), false);
    }

    private static RescheduledSlot waitlisted(PatientNode n) {
        return new RescheduledSlot(n.appointment(), n.originalStart(), n.originalEnd(),
                null, null, n.delayMinutes(), true);
    }

    // ------------------------------------------------------------------ exact search

    /** All mutable state of one optimisation call - this is what makes the optimizer thread-safe. */
    private static final class SearchContext {
        final List<PatientNode> nodes;
        final LocalDateTime hardBoundary;
        final boolean[] used;
        final long budget;
        long expanded;
        double bestTotalCost = Double.POSITIVE_INFINITY;
        List<RescheduledSlot> bestSchedule;

        SearchContext(List<PatientNode> nodes, LocalDateTime hardBoundary, long budget) {
            this.nodes = nodes;
            this.hardBoundary = hardBoundary;
            this.used = new boolean[nodes.size()];
            this.budget = budget;
        }

        double remainingLowerBound() {
            double lb = 0;
            for (int j = 0; j < nodes.size(); j++) {
                if (!used[j]) lb += nodes.get(j).costLowerBound();
            }
            return lb;
        }

        void search(List<RescheduledSlot> current, LocalDateTime cursor, double cost) {
            if (++expanded > budget) {
                return; // anytime: keep best-so-far
            }
            if (current.size() == nodes.size()) {
                if (cost < bestTotalCost) {
                    bestTotalCost = cost;
                    bestSchedule = new ArrayList<>(current);
                }
                return;
            }
            if (cost + remainingLowerBound() >= bestTotalCost) {
                return; // admissible bound: this branch cannot beat the incumbent
            }
            if (missedPunctual(nodes, used, cursor)) {
                return;
            }

            for (int i = 0; i < nodes.size(); i++) {
                if (used[i]) continue;
                PatientNode candidate = nodes.get(i);

                Placement p = evaluate(nodes, used, i, cursor, hardBoundary);
                if (p != null) {
                    used[i] = true;
                    current.add(placed(candidate, p));
                    search(current, p.end(), cost + p.cost());
                    current.remove(current.size() - 1);
                    used[i] = false;
                }

                // Last resort, late patients only: overflow to the waitlist.
                if (candidate.isLate()) {
                    used[i] = true;
                    current.add(waitlisted(candidate));
                    search(current, cursor, cost + candidate.overflowPenalty());
                    current.remove(current.size() - 1);
                    used[i] = false;
                }
            }
        }
    }

    // ------------------------------------------------------------------ greedy fallback

    /**
     * O(n^2) heuristic obeying the same hard constraints: repeatedly place the cheapest feasible
     * patient; if none is feasible, overflow the late patient with the smallest penalty; if only
     * punctual patients remain, keep them at their original slots (always valid, since originals
     * never overlap).
     */
    private static List<RescheduledSlot> greedy(List<PatientNode> nodes, LocalDateTime windowStart,
                                                LocalDateTime hardBoundary) {
        int n = nodes.size();
        boolean[] used = new boolean[n];
        List<RescheduledSlot> plan = new ArrayList<>(n);
        LocalDateTime cursor = windowStart;

        for (int step = 0; step < n; step++) {
            int bestIdx = -1;
            Placement best = null;
            for (int i = 0; i < n; i++) {
                if (used[i]) continue;
                Placement p = evaluate(nodes, used, i, cursor, hardBoundary);
                if (p != null && (best == null || p.cost() < best.cost())) {
                    best = p;
                    bestIdx = i;
                }
            }
            if (best != null) {
                used[bestIdx] = true;
                plan.add(placed(nodes.get(bestIdx), best));
                cursor = best.end();
                continue;
            }
            int lateIdx = -1;
            for (int i = 0; i < n; i++) {
                if (!used[i] && nodes.get(i).isLate()
                        && (lateIdx < 0 || nodes.get(i).overflowPenalty() < nodes.get(lateIdx).overflowPenalty())) {
                    lateIdx = i;
                }
            }
            if (lateIdx >= 0) {
                used[lateIdx] = true;
                plan.add(waitlisted(nodes.get(lateIdx)));
                continue;
            }
            for (int i = 0; i < n; i++) { // only punctual patients left: original slots
                if (!used[i]) {
                    PatientNode p = nodes.get(i);
                    used[i] = true;
                    plan.add(new RescheduledSlot(p.appointment(), p.originalStart(), p.originalEnd(),
                            p.originalStart(), p.originalEnd(), p.delayMinutes(), false));
                    if (p.originalEnd().isAfter(cursor)) cursor = p.originalEnd();
                }
            }
            break;
        }
        return plan;
    }
}
