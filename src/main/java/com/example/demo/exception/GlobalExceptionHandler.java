package com.example.demo.exception;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.format.DateTimeParseException;

/**
 * Central, consistent error mapping (RFC 7807 {@link ProblemDetail} bodies).
 * Spring picks the most specific handler, so {@link AppointmentNotFoundException} (a subclass of
 * {@link IllegalArgumentException}) returns 404 while other argument errors return 400.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(AppointmentNotFoundException.class)
    public ProblemDetail notFound(AppointmentNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "Appointment not found", e.getMessage());
    }

    @ExceptionHandler(SchedulingConflictException.class)
    public ProblemDetail conflict(SchedulingConflictException e) {
        ProblemDetail pd = problem(HttpStatus.CONFLICT, "Scheduling conflict", e.getMessage());
        pd.setProperty("conflictingAppointmentId", e.getConflictingAppointmentId());
        return pd;
    }

    @ExceptionHandler(IllegalStateException.class)
    public ProblemDetail illegalState(IllegalStateException e) {
        return problem(HttpStatus.CONFLICT, "Conflict", e.getMessage());
    }

    /** Last line of defence: the DB unique key caught a race between application instances. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail race(DataIntegrityViolationException e) {
        return problem(HttpStatus.CONFLICT, "Slot just taken",
                "The slot was taken by another user a moment ago, please choose another time.");
    }

    @ExceptionHandler({IllegalArgumentException.class, DateTimeParseException.class,
            HttpMessageNotReadableException.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    public ProblemDetail badRequest(Exception e) {
        String detail = e instanceof HttpMessageNotReadableException
                ? "Malformed request body (expected date format yyyy-MM-dd'T'HH:mm)"
                : e.getMessage();
        return problem(HttpStatus.BAD_REQUEST, "Invalid request", detail);
    }

    private static ProblemDetail problem(HttpStatus status, String title, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(title);
        return pd;
    }
}
