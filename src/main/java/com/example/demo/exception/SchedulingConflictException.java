package com.example.demo.exception;

import java.time.LocalDateTime;

/**
 * Thrown when a requested slot overlaps an existing appointment (half-open {@code [start, end)}).
 * Extends {@link IllegalStateException}: the request is valid, but the calendar's current state
 * does not allow it. Mapped to HTTP 409 Conflict.
 */
public class SchedulingConflictException extends IllegalStateException {

    private final Long conflictingAppointmentId;

    public SchedulingConflictException(Long conflictingAppointmentId,
                                       LocalDateTime existingStart, LocalDateTime existingEnd,
                                       LocalDateTime requestedStart, LocalDateTime requestedEnd) {
        super("Conflict detected: requested [" + requestedStart + ", " + requestedEnd
                + ") overlaps appointment #" + conflictingAppointmentId
                + " [" + existingStart + ", " + existingEnd + ")");
        this.conflictingAppointmentId = conflictingAppointmentId;
    }

    public Long getConflictingAppointmentId() {
        return conflictingAppointmentId;
    }
}
