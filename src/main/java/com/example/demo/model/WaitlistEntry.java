package com.example.demo.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A patient waiting for a freed slot, ordered by a <b>time-invariant</b> priority key.
 *
 * <h2>The scoring model</h2>
 * The business rule is a linear "aging" score evaluated at time {@code t}:
 * <pre>
 *   score(t) = W_WAIT * hoursWaited(t) + W_URGENCY * urgency
 *            = W_WAIT * (t - requestTime) + W_URGENCY * urgency
 * </pre>
 *
 * <h2>Why the score must not be computed inside {@code compareTo}</h2>
 * A {@link java.util.PriorityQueue} is a binary heap: it only re-orders an element when it is
 * inserted or polled. If {@code compareTo} reads the clock, the ordering of elements already in the
 * heap changes silently and the heap invariant is broken - {@code poll()} can then return the wrong
 * patient. Truncating to whole hours ({@code toHours()}) made it worse: two comparisons a
 * millisecond apart could disagree, violating the {@code Comparable} contract.
 *
 * <h2>The fix: compare an anchor instead of a score</h2>
 * For any two entries {@code a}, {@code b} at the same instant {@code t}:
 * <pre>
 *   score_a(t) - score_b(t) = W_WAIT * (requestTime_b - requestTime_a) + W_URGENCY * (urgency_a - urgency_b)
 * </pre>
 * The {@code t} terms cancel, so the relative order <b>never changes over time</b>. Dividing by
 * {@code W_WAIT} gives an equivalent key, a "virtual request time":
 * <pre>
 *   priorityAnchor = requestTime - urgency * (W_URGENCY / W_WAIT) hours
 * </pre>
 * The <b>earliest</b> anchor is the highest score. With the default weights each urgency level is
 * worth exactly 400 minutes (6h40m) of waiting. The key is computed once, in the constructor, so the
 * heap invariant holds forever and comparisons are O(1) and allocation-free.
 * Ties are broken by a global insertion sequence, giving strict FIFO fairness.
 */
public final class WaitlistEntry implements Comparable<WaitlistEntry> {

    public static final int MIN_URGENCY = 1;
    public static final int MAX_URGENCY = 5;
    public static final double WAIT_WEIGHT_PER_HOUR = 1.5;
    public static final double URGENCY_WEIGHT = 10.0;

    /** One urgency level expressed as equivalent waiting time: (10 / 1.5) h = 24,000 s. */
    static final long SECONDS_PER_URGENCY_LEVEL = Math.round(URGENCY_WEIGHT / WAIT_WEIGHT_PER_HOUR * 3600);

    private static final AtomicLong SEQUENCE = new AtomicLong();

    private static final Comparator<WaitlistEntry> ORDER =
            Comparator.comparing((WaitlistEntry e) -> e.priorityAnchor)
                      .thenComparingLong(e -> e.sequence);

    @Schema(description = "Patient / original appointment id (optional)", example = "12")
    private final Long id;
    @Schema(description = "Doctor id", example = "3", requiredMode = Schema.RequiredMode.REQUIRED)
    private final Long doctorId;
    @Schema(description = "Patient name", example = "DANA", requiredMode = Schema.RequiredMode.REQUIRED)
    private final String patientName;
    @Schema(description = "1 (routine) .. 5 (urgent)", example = "4", requiredMode = Schema.RequiredMode.REQUIRED)
    private final int urgencyLevel;
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    @Schema(accessMode = Schema.AccessMode.READ_ONLY)
    private final LocalDateTime requestTime;

    @JsonIgnore private final LocalDateTime priorityAnchor;
    @JsonIgnore private final long sequence;

    /** JSON / API constructor - the request time is always assigned by the server. */
    @JsonCreator
    public WaitlistEntry(@JsonProperty("id") Long id,
                         @JsonProperty("doctorId") Long doctorId,
                         @JsonProperty("patientName") String patientName,
                         @JsonProperty("urgencyLevel") int urgencyLevel) {
        this(id, doctorId, patientName, urgencyLevel, LocalDateTime.now(Clock.systemDefaultZone()));
    }

    /** Full constructor with an explicit request time (deterministic tests, data migration). */
    public WaitlistEntry(Long id, Long doctorId, String patientName, int urgencyLevel, LocalDateTime requestTime) {
        if (doctorId == null) {
            throw new IllegalArgumentException("doctorId is required");
        }
        if (patientName == null || patientName.isBlank()) {
            throw new IllegalArgumentException("patientName is required");
        }
        if (urgencyLevel < MIN_URGENCY || urgencyLevel > MAX_URGENCY) {
            throw new IllegalArgumentException(
                    "urgencyLevel must be between " + MIN_URGENCY + " and " + MAX_URGENCY + " but was " + urgencyLevel);
        }
        this.id = id;
        this.doctorId = doctorId;
        this.patientName = patientName.strip();
        this.urgencyLevel = urgencyLevel;
        this.requestTime = Objects.requireNonNull(requestTime, "requestTime");
        this.priorityAnchor = requestTime.minusSeconds(urgencyLevel * SECONDS_PER_URGENCY_LEVEL);
        this.sequence = SEQUENCE.incrementAndGet();
    }

    /** The human-readable score at {@code now} (fractional hours - no truncation). For display only. */
    public double calculateScore(LocalDateTime now) {
        double waitHours = Math.max(0, Duration.between(requestTime, now).toMillis()) / 3_600_000.0;
        return WAIT_WEIGHT_PER_HOUR * waitHours + URGENCY_WEIGHT * urgencyLevel;
    }

    /** Current score; never used for ordering. */
    @JsonProperty(value = "currentScore", access = JsonProperty.Access.READ_ONLY)
    public double calculateScore() {
        return calculateScore(LocalDateTime.now());
    }

    /** Higher score first == earlier anchor first. Consistent, transitive and time-invariant. */
    @Override
    public int compareTo(WaitlistEntry other) {
        return ORDER.compare(this, other);
    }

    public Long getId() { return id; }
    public Long getDoctorId() { return doctorId; }
    public String getPatientName() { return patientName; }
    public int getUrgencyLevel() { return urgencyLevel; }
    public LocalDateTime getRequestTime() { return requestTime; }
    @JsonIgnore public LocalDateTime getPriorityAnchor() { return priorityAnchor; }

    @Override
    public String toString() {
        return "WaitlistEntry[" + patientName + ", urgency=" + urgencyLevel + ", requested=" + requestTime + "]";
    }
}
