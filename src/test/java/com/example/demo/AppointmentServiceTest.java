package com.example.demo;

import com.example.demo.exception.AppointmentNotFoundException;
import com.example.demo.model.Appointment;
import com.example.demo.model.WaitlistEntry;
import com.example.demo.repository.AppointmentRepository;
import com.example.demo.service.AppointmentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AppointmentServiceTest {

    /** Fixed "now": 2026-10-01 08:00 UTC - deterministic tests, no dependency on the real clock. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-01T08:00:00Z"), ZoneOffset.UTC);

    @Mock
    private AppointmentRepository repository;

    private AppointmentService service;
    private final Long doctorId = 1L;
    private final LocalDateTime baseTime = LocalDateTime.of(2026, 10, 2, 10, 0); // tomorrow 10:00

    @BeforeEach
    void setUp() {
        service = new AppointmentService(repository, TransactionOperations.withoutTransaction(), CLOCK);
    }

    @Test
    void scheduleAppointment_whenNoOverlap_shouldSaveSuccessfully() {
        when(repository.findByDoctorId(doctorId)).thenReturn(List.of());
        Appointment newApp = new Appointment(doctorId, "Alice", baseTime, baseTime.plusMinutes(45));
        when(repository.save(newApp)).thenReturn(newApp);

        Appointment result = service.scheduleAppointment(newApp);

        assertEquals("Alice", result.getPatientName());
        verify(repository, times(1)).save(newApp);
    }

    @Test
    void scheduleAppointment_whenDifferentDurationsOverlap_shouldThrowConflict() {
        Appointment existingApp = new Appointment(doctorId, "Bob", baseTime, baseTime.plusMinutes(90));
        existingApp.setId(101L);
        when(repository.findByDoctorId(doctorId)).thenReturn(List.of(existingApp));

        Appointment conflictingApp = new Appointment(doctorId, "Charlie",
                baseTime.plusMinutes(30), baseTime.plusMinutes(75));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> service.scheduleAppointment(conflictingApp));

        assertTrue(exception.getMessage().contains("Conflict detected"));
        assertTrue(exception.getMessage().contains("101"));
        verify(repository, never()).save(any());
    }

    @Test
    void scheduleAppointment_backToBackSlots_areNotAConflict() {
        Appointment existing = new Appointment(doctorId, "Bob", baseTime, baseTime.plusMinutes(30));
        existing.setId(5L);
        when(repository.findByDoctorId(doctorId)).thenReturn(List.of(existing));
        Appointment next = new Appointment(doctorId, "Dana", baseTime.plusMinutes(30), baseTime.plusMinutes(60));
        when(repository.save(next)).thenReturn(next);

        assertSame(next, service.scheduleAppointment(next));
    }

    @Test
    void scheduleAppointment_rejectsInvalidInput() {
        assertThrows(IllegalArgumentException.class, () -> service.scheduleAppointment(null));
        assertThrows(IllegalArgumentException.class, () -> service.scheduleAppointment(
                new Appointment(null, "A", baseTime, baseTime.plusMinutes(10))));
        assertThrows(IllegalArgumentException.class, () -> service.scheduleAppointment(
                new Appointment(doctorId, "  ", baseTime, baseTime.plusMinutes(10))));
        assertThrows(IllegalArgumentException.class, () -> service.scheduleAppointment(
                new Appointment(doctorId, "A", baseTime, baseTime)));               // zero length
        assertThrows(IllegalArgumentException.class, () -> service.scheduleAppointment(
                new Appointment(doctorId, "A", baseTime, baseTime.minusMinutes(5)))); // reversed
        verify(repository, never()).save(any());
    }

    @Test
    void scheduleAppointment_ignoresClientSuppliedId_soExistingRowsCannotBeOverwritten() {
        when(repository.findByDoctorId(doctorId)).thenReturn(List.of());
        Appointment app = new Appointment(doctorId, "Eve", baseTime, baseTime.plusMinutes(20));
        app.setId(42L);
        when(repository.save(app)).thenReturn(app);

        service.scheduleAppointment(app);

        assertNull(app.getId());
    }

    @Test
    void cancelAppointment_unknownId_throwsNotFound() {
        when(repository.findById(9L)).thenReturn(Optional.empty());
        assertThrows(AppointmentNotFoundException.class, () -> service.cancelAppointment(9L));
    }

    @Test
    void cancelAppointment_promotesHighestPriorityPatient() {
        Appointment app = new Appointment(doctorId, "Bob", baseTime, baseTime.plusMinutes(30));
        app.setId(7L);
        when(repository.findById(7L)).thenReturn(Optional.of(app));
        when(repository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));

        LocalDateTime t = LocalDateTime.of(2026, 10, 1, 7, 0);
        service.addToWaitlist(new WaitlistEntry(1L, doctorId, "Routine", 1, t));
        service.addToWaitlist(new WaitlistEntry(2L, doctorId, "Urgent", 5, t.plusMinutes(30)));

        Optional<Appointment> reassigned = service.cancelAppointment(7L);

        assertEquals("Urgent", reassigned.orElseThrow().getPatientName());
        assertEquals(baseTime, reassigned.get().getStartTime());
        assertEquals(1, service.getWaitlistSize(doctorId));
    }

    @Test
    void cancelAppointment_whenSaveFails_patientKeepsPlaceInQueue() {
        Appointment app = new Appointment(doctorId, "Bob", baseTime, baseTime.plusMinutes(30));
        app.setId(7L);
        when(repository.findById(7L)).thenReturn(Optional.of(app));
        when(repository.save(any(Appointment.class))).thenThrow(new RuntimeException("DB down"));
        service.addToWaitlist(new WaitlistEntry(1L, doctorId, "Waiting", 3, LocalDateTime.of(2026, 10, 1, 7, 0)));

        assertThrows(RuntimeException.class, () -> service.cancelAppointment(7L));

        assertEquals(1, service.getWaitlistSize(doctorId), "a failed transaction must not lose the patient");
    }

    @Test
    void cancelAppointment_pastSlot_isNotReassigned() {
        Appointment past = new Appointment(doctorId, "Bob", LocalDateTime.of(2026, 9, 30, 10, 0),
                LocalDateTime.of(2026, 9, 30, 10, 30));
        past.setId(8L);
        when(repository.findById(8L)).thenReturn(Optional.of(past));
        service.addToWaitlist(new WaitlistEntry(1L, doctorId, "Waiting", 3, LocalDateTime.of(2026, 10, 1, 7, 0)));

        assertTrue(service.cancelAppointment(8L).isEmpty());
        assertEquals(1, service.getWaitlistSize(doctorId));
        verify(repository, never()).save(any());
    }

    @Test
    void addToWaitlist_rejectsDuplicatePatient() {
        LocalDateTime t = LocalDateTime.of(2026, 10, 1, 7, 0);
        service.addToWaitlist(new WaitlistEntry(1L, doctorId, "Dana", 3, t));
        assertThrows(IllegalStateException.class,
                () -> service.addToWaitlist(new WaitlistEntry(1L, doctorId, "Dana", 3, t)));
        assertEquals(1, service.getWaitlistSize(doctorId));
    }

    @Test
    void reportPatientEta_validatesInput() {
        assertThrows(IllegalArgumentException.class, () -> service.reportPatientEta(1L, null, 3));
        assertThrows(IllegalArgumentException.class, () -> service.reportPatientEta(1L, baseTime, 0));
        assertThrows(IllegalArgumentException.class, () -> service.reportPatientEta(1L, baseTime, 6));
        when(repository.findById(1L)).thenReturn(Optional.empty());
        assertThrows(AppointmentNotFoundException.class, () -> service.reportPatientEta(1L, baseTime, 3));
    }
}
