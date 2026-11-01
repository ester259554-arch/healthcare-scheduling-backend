package com.example.demo;

import com.example.demo.util.IntervalTree;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class IntervalTreeTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 10, 1, 9, 0);

    @Test
    void testSchedulingConflictDetection() {
        IntervalTree tree = new IntervalTree();
        tree.insert(1L, BASE, BASE.plusHours(1));               // 09:00-10:00
        tree.insert(2L, BASE.plusHours(2), BASE.plusHours(3));  // 11:00-12:00

        IntervalTree.IntervalNode conflict = tree.findOverlap(BASE.plusMinutes(30), BASE.plusMinutes(90));
        assertNotNull(conflict);
        assertEquals(1L, conflict.appointmentId);

        assertNull(tree.findOverlap(BASE.plusHours(1), BASE.plusHours(2)), "10:00-11:00 is free (half-open)");
    }

    @Test
    void containedAndContainingIntervals_areConflicts() {
        IntervalTree tree = new IntervalTree();
        tree.insert(1L, BASE, BASE.plusHours(2));
        assertNotNull(tree.findOverlap(BASE.plusMinutes(10), BASE.plusMinutes(20)));  // inside
        assertNotNull(tree.findOverlap(BASE.minusHours(1), BASE.plusHours(3)));       // covers
        assertNotNull(tree.findOverlap(BASE, BASE.plusHours(2)));                     // identical
    }

    @Test
    void invalidIntervals_areRejected() {
        IntervalTree tree = new IntervalTree();
        assertThrows(IllegalArgumentException.class, () -> tree.insert(1L, BASE, BASE));
        assertThrows(IllegalArgumentException.class, () -> tree.insert(1L, BASE, BASE.minusMinutes(1)));
        assertThrows(IllegalArgumentException.class, () -> tree.insert(1L, null, BASE));
        assertThrows(IllegalArgumentException.class, () -> tree.findOverlap(BASE, BASE));
    }

    @Test
    void chronologicalInsertion_staysLogarithmic() {
        IntervalTree tree = new IntervalTree();
        int n = 10_000;
        for (int i = 0; i < n; i++) {
            tree.insert((long) i, BASE.plusMinutes(i * 10L), BASE.plusMinutes(i * 10L + 10));
        }
        assertEquals(n, tree.size());
        // AVL bound: h < 1.4405 * log2(n + 2). An unbalanced BST would have height 10,000.
        assertTrue(tree.height() <= 1.4405 * (Math.log(n + 2) / Math.log(2)), "height=" + tree.height());
    }

    @Test
    void remove_keepsMaxAugmentationCorrect() {
        IntervalTree tree = new IntervalTree();
        tree.insert(1L, BASE, BASE.plusHours(8));                     // very long interval
        tree.insert(2L, BASE.plusHours(1), BASE.plusMinutes(70));
        tree.insert(3L, BASE.plusHours(2), BASE.plusMinutes(130));

        assertTrue(tree.remove(1L, BASE));
        assertFalse(tree.remove(1L, BASE), "already removed");
        assertEquals(2, tree.size());
        assertNull(tree.findOverlap(BASE.plusHours(5), BASE.plusHours(6)),
                "stale max would make the tree report a phantom conflict");
        assertEquals(2L, tree.findOverlap(BASE.plusMinutes(65), BASE.plusMinutes(66)).appointmentId);
    }

    @Test
    void sameStartTimes_areStoredAndRemovedIndependently() {
        IntervalTree tree = new IntervalTree();
        tree.insert(1L, BASE, BASE.plusMinutes(10));
        tree.insert(2L, BASE, BASE.plusMinutes(20));
        assertTrue(tree.remove(1L, BASE));
        assertEquals(2L, tree.findOverlap(BASE.plusMinutes(15), BASE.plusMinutes(16)).appointmentId);
    }

    /** Randomised differential test against a brute-force oracle, including deletions. */
    @Test
    void randomised_matchesBruteForce() {
        Random rnd = new Random(42);
        IntervalTree tree = new IntervalTree();
        List<long[]> oracle = new ArrayList<>(); // {id, startMin, endMin}

        for (int step = 0; step < 5_000; step++) {
            if (!oracle.isEmpty() && rnd.nextInt(4) == 0) {
                long[] victim = oracle.remove(rnd.nextInt(oracle.size()));
                assertTrue(tree.remove(victim[0], BASE.plusMinutes(victim[1])));
            } else {
                long s = rnd.nextInt(10_000), e = s + 1 + rnd.nextInt(120);
                tree.insert((long) step, BASE.plusMinutes(s), BASE.plusMinutes(e));
                oracle.add(new long[]{step, s, e});
            }
            long qs = rnd.nextInt(10_000), qe = qs + 1 + rnd.nextInt(120);
            long expected = oracle.stream().filter(o -> o[1] < qe && qs < o[2]).count();

            assertEquals(expected, tree.findAllOverlaps(BASE.plusMinutes(qs), BASE.plusMinutes(qe)).size());
            assertEquals(expected > 0, tree.findOverlap(BASE.plusMinutes(qs), BASE.plusMinutes(qe)) != null);
        }
        assertEquals(oracle.size(), tree.size());
    }
}
