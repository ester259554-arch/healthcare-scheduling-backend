package com.example.demo.util;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Self-balancing (AVL) augmented Interval Tree for appointment conflict detection.
 *
 * <h2>Interval semantics</h2>
 * Every interval is <b>half-open</b>: {@code [start, end)}. Two appointments that only touch
 * (one ends at 10:00, the next starts at 10:00) do <b>not</b> overlap. Two intervals
 * {@code [s1, e1)} and {@code [s2, e2)} overlap iff {@code s1 < e2 && s2 < e1}.
 *
 * <h2>Structure</h2>
 * <ul>
 *   <li>BST key: {@code (start, appointmentId)} - the id breaks ties so equal start times are
 *       supported and every node is uniquely addressable for deletion.</li>
 *   <li>Augmentation: every node stores {@code max} = the latest {@code end} in its subtree.</li>
 *   <li>Balance: AVL rotations keep the height at most {@code ~1.44 * log2(n)}. A plain BST
 *       degenerates into a linked list when appointments are inserted in chronological order -
 *       which is exactly how a calendar is usually filled - turning every query into O(n).</li>
 * </ul>
 *
 * <h2>Complexity</h2>
 * <table>
 *   <tr><th>Operation</th><th>Time</th></tr>
 *   <tr><td>{@link #insert}</td><td>O(log n)</td></tr>
 *   <tr><td>{@link #remove}</td><td>O(log n)</td></tr>
 *   <tr><td>{@link #findOverlap} (any conflict)</td><td>O(log n)</td></tr>
 *   <tr><td>{@link #findAllOverlaps}</td><td>O(log n + k), k = number of results</td></tr>
 * </table>
 *
 * <h2>Why {@link #findOverlap} may discard the right subtree</h2>
 * If {@code left.max > queryStart} but no interval in the left subtree overlaps the query, then
 * the interval {@code I} that realises {@code left.max} must start at or after {@code queryEnd}
 * (it ends after the query starts, yet does not overlap). Every node in the right subtree starts
 * at or after {@code I.start >= queryEnd}, so none of them can overlap either. Hence exactly one
 * root-to-leaf path is visited.
 *
 * <p>This class is <b>not thread-safe</b>; callers serialise access (see {@code AppointmentService}).
 */
public final class IntervalTree {

    /** A single appointment interval stored in the tree. */
    public static final class IntervalNode {
        public Long appointmentId;
        public LocalDateTime start;
        public LocalDateTime end;
        /** Latest end time in this node's subtree (the augmentation). */
        public LocalDateTime max;

        public IntervalNode left;
        public IntervalNode right;
        int height = 1;

        public IntervalNode(Long appointmentId, LocalDateTime start, LocalDateTime end) {
            this.appointmentId = appointmentId;
            this.start = start;
            this.end = end;
            this.max = end;
        }

        /** Half-open overlap test: {@code [start, end)} vs {@code [otherStart, otherEnd)}. */
        public boolean overlapsWith(LocalDateTime otherStart, LocalDateTime otherEnd) {
            return this.start.isBefore(otherEnd) && otherStart.isBefore(this.end);
        }

        @Override
        public String toString() {
            return "#" + appointmentId + " [" + start + ", " + end + ")";
        }
    }

    /** Orders nodes by start time, then by id (null ids first) so keys are unique. */
    private static final Comparator<Long> ID_ORDER = Comparator.nullsFirst(Comparator.naturalOrder());

    private IntervalNode root;
    private int size;

    // ------------------------------------------------------------------ public API

    /**
     * Inserts the interval {@code [start, end)}.
     *
     * @throws IllegalArgumentException if a bound is null or {@code start >= end}
     */
    public void insert(Long appointmentId, LocalDateTime start, LocalDateTime end) {
        validate(start, end);
        root = insert(root, new IntervalNode(appointmentId, start, end));
        size++;
    }

    /**
     * Removes the interval identified by {@code (appointmentId, start)}.
     *
     * @return {@code true} if a node was removed
     */
    public boolean remove(Long appointmentId, LocalDateTime start) {
        Objects.requireNonNull(start, "start must not be null");
        int before = size;
        root = remove(root, appointmentId, start);
        return size < before;
    }

    /**
     * Returns <b>any</b> stored interval overlapping {@code [start, end)}, or {@code null}.
     * Visits a single root-to-leaf path: O(log n).
     */
    public IntervalNode findOverlap(LocalDateTime start, LocalDateTime end) {
        validate(start, end);
        IntervalNode node = root;
        while (node != null) {
            if (node.overlapsWith(start, end)) {
                return node;
            }
            // See class Javadoc for the correctness argument of this single-branch descent.
            node = (node.left != null && node.left.max.isAfter(start)) ? node.left : node.right;
        }
        return null;
    }

    /** Returns <b>all</b> stored intervals overlapping {@code [start, end)}, ordered by start. */
    public List<IntervalNode> findAllOverlaps(LocalDateTime start, LocalDateTime end) {
        validate(start, end);
        List<IntervalNode> result = new ArrayList<>();
        collectOverlaps(root, start, end, result);
        return result;
    }

    public int size() { return size; }

    public boolean isEmpty() { return size == 0; }

    /** Height of the tree (0 when empty). Exposed so tests can prove the AVL balance guarantee. */
    public int height() { return height(root); }

    // ------------------------------------------------------------------ internals

    private static void validate(LocalDateTime start, LocalDateTime end) {
        if (start == null || end == null) {
            throw new IllegalArgumentException("Interval bounds must not be null");
        }
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("Interval start (" + start + ") must be before end (" + end + ")");
        }
    }

    private static int compareKey(LocalDateTime s1, Long id1, LocalDateTime s2, Long id2) {
        int c = s1.compareTo(s2);
        return c != 0 ? c : ID_ORDER.compare(id1, id2);
    }

    private static IntervalNode insert(IntervalNode node, IntervalNode fresh) {
        if (node == null) {
            return fresh;
        }
        if (compareKey(fresh.start, fresh.appointmentId, node.start, node.appointmentId) < 0) {
            node.left = insert(node.left, fresh);
        } else {
            node.right = insert(node.right, fresh);
        }
        return rebalance(node);
    }

    private IntervalNode remove(IntervalNode node, Long id, LocalDateTime start) {
        if (node == null) {
            return null;
        }
        int c = compareKey(start, id, node.start, node.appointmentId);
        if (c < 0) {
            node.left = remove(node.left, id, start);
        } else if (c > 0) {
            node.right = remove(node.right, id, start);
        } else {
            size--;
            if (node.left == null) return node.right;
            if (node.right == null) return node.left;
            // Two children: move the in-order successor's payload here, then delete the successor.
            IntervalNode successor = node.right;
            while (successor.left != null) successor = successor.left;
            node.appointmentId = successor.appointmentId;
            node.start = successor.start;
            node.end = successor.end;
            size++; // the recursive call below will decrement again
            node.right = remove(node.right, successor.appointmentId, successor.start);
        }
        // Rebalancing also recomputes `max` along the whole path - the classic bug in naive
        // interval-tree deletion is forgetting this, which silently hides future conflicts.
        return rebalance(node);
    }

    private static void collectOverlaps(IntervalNode node, LocalDateTime start, LocalDateTime end,
                                        List<IntervalNode> out) {
        if (node == null || !node.max.isAfter(start)) {
            return; // nothing in this subtree ends after the query starts
        }
        collectOverlaps(node.left, start, end, out);
        if (node.overlapsWith(start, end)) {
            out.add(node);
        }
        if (node.start.isBefore(end)) { // right subtree starts even later
            collectOverlaps(node.right, start, end, out);
        }
    }

    private static int height(IntervalNode n) { return n == null ? 0 : n.height; }

    private static void update(IntervalNode n) {
        n.height = 1 + Math.max(height(n.left), height(n.right));
        LocalDateTime max = n.end;
        if (n.left != null && n.left.max.isAfter(max)) max = n.left.max;
        if (n.right != null && n.right.max.isAfter(max)) max = n.right.max;
        n.max = max;
    }

    private static IntervalNode rotateRight(IntervalNode y) {
        IntervalNode x = y.left;
        y.left = x.right;
        x.right = y;
        update(y);
        update(x);
        return x;
    }

    private static IntervalNode rotateLeft(IntervalNode x) {
        IntervalNode y = x.right;
        x.right = y.left;
        y.left = x;
        update(x);
        update(y);
        return y;
    }

    private static IntervalNode rebalance(IntervalNode n) {
        update(n);
        int balance = height(n.left) - height(n.right);
        if (balance > 1) {
            if (height(n.left.left) < height(n.left.right)) n.left = rotateLeft(n.left);
            return rotateRight(n);
        }
        if (balance < -1) {
            if (height(n.right.right) < height(n.right.left)) n.right = rotateRight(n.right);
            return rotateLeft(n);
        }
        return n;
    }
}
