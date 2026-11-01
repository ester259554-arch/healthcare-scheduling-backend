package com.example.demo;

import com.example.demo.model.Appointment;
import com.example.demo.util.RealTimeEtaOptimizer;
import com.example.demo.util.RealTimeEtaOptimizer.RescheduledSlot;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** Pure unit tests (no Spring context) for invariants and edge cases of the optimizer. */
class RealTimeEtaOptimizerEdgeCaseTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 10, 25, 9, 0);

    private static Appointment app(long id, int startOffset, int duration) {
        Appointment a = new Appointment(1L, "P" + id, BASE.plusMinutes(startOffset), BASE.plusMinutes(startOffset + duration));
        a.setId(id);
        return a;
    }

    /** Hard constraints every plan must satisfy, whatever the input. */
    private static void assertValidPlan(List<Appointment> apps, Map<Long, LocalDateTime> etas,
                                        LocalDateTime boundary, List<RescheduledSlot> plan) {
        assertEquals(apps.size(), plan.size(), "every appointment appears exactly once");
        List<RescheduledSlot> placed = new ArrayList<>();
        for (RescheduledSlot s : plan) {
            LocalDateTime eta = etas.getOrDefault(s.appointment().getId(), s.oldStart());
            boolean late = eta.isAfter(s.oldStart());
            if (s.wasMovedToWaitlist()) {
                assertTrue(late, "only late patients may overflow");
                continue;
            }
            assertFalse(s.newStart().isBefore(eta), "never starts before arrival");
            if (!late) assertFalse(s.newStart().isAfter(s.oldStart()), "punctual patient delayed");
            if (boundary != null) assertFalse(s.newEnd().isAfter(boundary), "boundary exceeded");
            placed.add(s);
        }
        placed.sort((a, b) -> a.newStart().compareTo(b.newStart()));
        for (int i = 1; i < placed.size(); i++) {
            assertFalse(placed.get(i).newStart().isBefore(placed.get(i - 1).newEnd()), "double-booked doctor");
        }
    }

    @Test
    void emptyAndNullInput_returnEmptyPlan() {
        RealTimeEtaOptimizer opt = new RealTimeEtaOptimizer();
        assertTrue(opt.optimizeWindow(null, Map.of(), null).isEmpty());
        assertTrue(opt.optimizeWindow(List.of(), Map.of(), null).isEmpty());
    }

    @Test
    void noEtaReported_keepsScheduleUnchanged() {
        List<Appointment> apps = List.of(app(1, 0, 20), app(2, 20, 20), app(3, 40, 20));
        List<RescheduledSlot> plan = new RealTimeEtaOptimizer().optimizeWindow(apps, null, BASE.plusHours(2));
        plan.forEach(s -> assertFalse(s.isChanged()));
    }

    @Test
    void singleLatePatient_beyondBoundary_overflowsToWaitlist() {
        List<Appointment> apps = List.of(app(1, 0, 20));
        Map<Long, LocalDateTime> etas = Map.of(1L, BASE.plusHours(3));
        List<RescheduledSlot> plan = new RealTimeEtaOptimizer().optimizeWindow(apps, etas, BASE.plusHours(1));
        assertTrue(plan.get(0).wasMovedToWaitlist());
    }

    @Test
    void earlyArrival_alone_isNeverPulledEarlierThanEta() {
        List<Appointment> apps = List.of(app(1, 60, 20));
        Map<Long, LocalDateTime> etas = Map.of(1L, BASE.plusMinutes(50));
        RescheduledSlot s = new RealTimeEtaOptimizer().optimizeWindow(apps, etas, BASE.plusHours(3)).get(0);
        assertFalse(s.newStart().isBefore(BASE.plusMinutes(50)));
        assertFalse(s.newStart().isAfter(BASE.plusMinutes(60)));
    }

    /** Large windows exercise the greedy fallback; constraints must still hold. */
    @Test
    void largeWindow_usesFallback_andRespectsAllConstraints() {
        List<Appointment> apps = new ArrayList<>();
        Map<Long, LocalDateTime> etas = new HashMap<>();
        for (int i = 0; i < 25; i++) {
            apps.add(app(i + 1, i * 15, 15));
            int shift = switch (i % 4) { case 0 -> 20; case 1 -> -10; case 2 -> 0; default -> 45; };
            etas.put((long) i + 1, BASE.plusMinutes(i * 15L + shift));
        }
        LocalDateTime boundary = BASE.plusMinutes(25 * 15 + 30);
        List<RescheduledSlot> plan = new RealTimeEtaOptimizer().optimizeWindow(apps, etas, boundary);
        assertValidPlan(apps, etas, boundary, plan);
    }

    /** Tiny node budget forces the anytime / fallback path. */
    @Test
    void exhaustedBudget_stillReturnsValidPlan() {
        List<Appointment> apps = new ArrayList<>();
        Map<Long, LocalDateTime> etas = new HashMap<>();
        for (int i = 0; i < 8; i++) {
            apps.add(app(i + 1, i * 20, 20));
            etas.put((long) i + 1, BASE.plusMinutes(i * 20L + (i % 2 == 0 ? 25 : -15)));
        }
        LocalDateTime boundary = BASE.plusMinutes(8 * 20 + 20);
        List<RescheduledSlot> plan = new RealTimeEtaOptimizer(5).optimizeWindow(apps, etas, boundary);
        assertValidPlan(apps, etas, boundary, plan);
    }

    /**
     * Regression for the shared-mutable-state bug: one optimizer instance used by many threads
     * (different doctors are not mutually locked) must return the same result as a sequential run.
     */
    @Test
    void sharedInstance_isThreadSafe() throws Exception {
        RealTimeEtaOptimizer shared = new RealTimeEtaOptimizer();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int t = 0; t < 200; t++) {
                final int variant = t % 5;
                results.add(pool.submit(() -> {
                    List<Appointment> apps = new ArrayList<>();
                    Map<Long, LocalDateTime> etas = new HashMap<>();
                    for (int i = 0; i < 6; i++) {
                        apps.add(app(i + 1, i * 20, 20));
                        etas.put((long) i + 1, BASE.plusMinutes(i * 20L + ((i + variant) % 3 == 0 ? 15 : -10)));
                    }
                    List<RescheduledSlot> concurrent = shared.optimizeWindow(apps, etas, BASE.plusHours(3));
                    List<RescheduledSlot> sequential = new RealTimeEtaOptimizer().optimizeWindow(
                            apps.stream().map(a -> app(a.getId(), (int) java.time.Duration.between(BASE, a.getOriginalStartTime()).toMinutes(), 20)).toList(),
                            etas, BASE.plusHours(3));
                    for (int i = 0; i < concurrent.size(); i++) {
                        if (!concurrent.get(i).appointment().getId().equals(sequential.get(i).appointment().getId())
                                || !java.util.Objects.equals(concurrent.get(i).newStart(), sequential.get(i).newStart())) {
                            return false;
                        }
                    }
                    return true;
                }));
            }
            for (Future<Boolean> f : results) assertTrue(f.get());
        }
    }
}
