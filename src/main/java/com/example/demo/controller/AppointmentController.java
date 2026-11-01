package com.example.demo.controller;

import com.example.demo.model.Appointment;
import com.example.demo.model.WaitlistEntry;
import com.example.demo.service.AppointmentService;
import com.example.demo.util.RealTimeEtaOptimizer.RescheduledSlot;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * REST API. Error handling is centralised in
 * {@link com.example.demo.exception.GlobalExceptionHandler}, so handlers contain only the happy path.
 */
@RestController
@RequestMapping("/api/appointments")
public class AppointmentController {

    private static final DateTimeFormatter ETA_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");

    private final AppointmentService service;

    public AppointmentController(AppointmentService service) {
        this.service = service;
    }

    /** 201 Created | 400 invalid input | 409 overlapping slot. */
    @PostMapping
    public ResponseEntity<Appointment> createAppointment(@RequestBody Appointment appointment) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.scheduleAppointment(appointment));
    }

    @GetMapping
    public List<Appointment> getAllAppointments() {
        return service.getAllAppointments();
    }

    /** Adds a patient to the doctor's priority waitlist. 201 | 400 | 409 duplicate. */
    @PostMapping("/waitlist")
    public ResponseEntity<Map<String, Object>> addToWaitlist(@RequestBody WaitlistEntry entry) {
        service.addToWaitlist(entry);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "message", "Patient added to priority waitlist",
                "queueSize", service.getWaitlistSize(entry.getDoctorId())));
    }

    /** The doctor's waitlist, highest priority first. */
    @GetMapping("/waitlist/{doctorId}")
    public List<WaitlistEntry> getWaitlist(@PathVariable Long doctorId) {
        return service.getWaitlist(doctorId);
    }

    /** 200 with the reassigned appointment | 204 no reassignment | 404 unknown id. */
    @DeleteMapping("/{id}")
    public ResponseEntity<Appointment> cancelAppointment(@PathVariable Long id) {
        return service.cancelAppointment(id)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /** Reports a real-time ETA (format yyyy-MM-dd'T'HH:mm) and returns the re-optimised window. */
    @PostMapping("/{id}/eta")
    public List<RescheduledSlot> reportEta(@PathVariable Long id,
                                           @RequestParam String estimatedArrival,
                                           @RequestParam(defaultValue = "3") int urgencyIfWaitlisted) {
        LocalDateTime eta = LocalDateTime.parse(estimatedArrival, ETA_FORMAT); // 400 on bad format
        return service.reportPatientEta(id, eta, urgencyIfWaitlisted);
    }
}
