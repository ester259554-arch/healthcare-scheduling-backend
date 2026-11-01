package com.example.demo.exception;

/** Thrown when an appointment id does not exist. Mapped to HTTP 404 Not Found. */
public class AppointmentNotFoundException extends IllegalArgumentException {

    public AppointmentNotFoundException(Long id) {
        super("Appointment not found with id: " + id);
    }
}
