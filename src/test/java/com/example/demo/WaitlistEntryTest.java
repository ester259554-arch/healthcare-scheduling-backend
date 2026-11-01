package com.example.demo;

import com.example.demo.model.WaitlistEntry;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class WaitlistEntryTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 10, 1, 8, 0);

    @Test
    void higherUrgency_winsAtSameRequestTime() {
        PriorityQueue<WaitlistEntry> q = new PriorityQueue<>();
        q.add(new WaitlistEntry(1L, 1L, "Routine", 1, T0));
        q.add(new WaitlistEntry(2L, 1L, "Urgent", 5, T0));
        assertEquals("Urgent", q.poll().getPatientName());
    }

    @Test
    void oneUrgencyLevel_equals400MinutesOfWaiting() {
        // urgency 3 requested at T0 vs urgency 4 requested 400 minutes later -> identical score.
        WaitlistEntry a = new WaitlistEntry(1L, 1L, "A", 3, T0);
        WaitlistEntry b = new WaitlistEntry(2L, 1L, "B", 4, T0.plusMinutes(400));
        assertEquals(a.getPriorityAnchor(), b.getPriorityAnchor());
        assertTrue(a.compareTo(b) < 0, "tie broken FIFO: a was inserted first");

        // One more minute of waiting for A makes A strictly better.
        WaitlistEntry c = new WaitlistEntry(3L, 1L, "C", 4, T0.plusMinutes(401));
        assertTrue(a.compareTo(c) < 0);
    }

    /** The ordering produced by the static anchor equals ordering by the live score at ANY instant. */
    @Test
    void anchorOrdering_matchesLiveScoreAtAnyTime() {
        Random rnd = new Random(7);
        List<WaitlistEntry> entries = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            entries.add(new WaitlistEntry((long) i, 1L, "P" + i, 1 + rnd.nextInt(5), T0.plusMinutes(rnd.nextInt(5000))));
        }
        LocalDateTime[] instants = {T0.plusDays(4), T0.plusDays(30), T0.plusYears(1)};
        for (LocalDateTime now : instants) {
            for (WaitlistEntry a : entries) {
                for (WaitlistEntry b : entries) {
                    double diff = a.calculateScore(now) - b.calculateScore(now);
                    if (Math.abs(diff) > 1e-6) {
                        assertEquals(diff > 0, a.compareTo(b) < 0, a + " vs " + b + " at " + now);
                    }
                }
            }
        }
    }

    @Test
    void invalidInput_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> new WaitlistEntry(1L, 1L, "A", 0, T0));
        assertThrows(IllegalArgumentException.class, () -> new WaitlistEntry(1L, 1L, "A", 6, T0));
        assertThrows(IllegalArgumentException.class, () -> new WaitlistEntry(1L, null, "A", 3, T0));
        assertThrows(IllegalArgumentException.class, () -> new WaitlistEntry(1L, 1L, " ", 3, T0));
    }
}
