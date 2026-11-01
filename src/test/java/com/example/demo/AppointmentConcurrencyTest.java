package com.example.demo;

import com.example.demo.model.Appointment;
import com.example.demo.service.AppointmentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDateTime;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
public class AppointmentConcurrencyTest {

    @Autowired
    private AppointmentService appointmentService;

    @Test
    void testConcurrentBookingConflict() throws InterruptedException {
        int numberOfThreads = 2;
        ExecutorService executor = Executors.newFixedThreadPool(numberOfThreads);
        
        CountDownLatch readyLatch = new CountDownLatch(numberOfThreads);
        CountDownLatch startGun = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numberOfThreads);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failureCount = new AtomicInteger(0);

        Long doctorId = 99L; // dedicated id for this test
        LocalDateTime startTime = LocalDateTime.of(2026, 11, 1, 10, 0);
        LocalDateTime endTime = LocalDateTime.of(2026, 11, 1, 10, 45);

        for (int i = 0; i < numberOfThreads; i++) {
            final String patientName = "Patient_" + i;
            executor.submit(() -> {
                readyLatch.countDown(); // at the starting line
                try {
                    startGun.await(); // wait for the starting gun
                    
                    Appointment appointment = new Appointment(doctorId, patientName, startTime, endTime);
                    appointmentService.scheduleAppointment(appointment);
                    successCount.incrementAndGet();
                } catch (Exception e) {
                    // the conflict surfaces here (IntervalTree check or DB unique constraint)
                    failureCount.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await(); // wait until both threads are ready
        startGun.countDown(); // fire: both threads hit the service at the same instant
        doneLatch.await(5, TimeUnit.SECONDS);
        executor.shutdown();

        // exactly one booking must win and the other must be rejected
        assertEquals(1, successCount.get(), "Exactly one booking should succeed");
        assertEquals(1, failureCount.get(), "The duplicate booking should fail");
    }

    /**
     * Regression: two DIFFERENT start times that overlap (10:00-10:45 and 10:15-11:00).
     * The DB unique key (doctorId, startTime) cannot catch this race - only the
     * "lock wraps transaction" design can. Exactly one booking must win.
     */
    @Test
    void testConcurrentOverlappingDifferentStartTimes() throws Exception {
        Long doctorId = 98L;
        LocalDateTime base = LocalDateTime.of(2026, 11, 2, 10, 0);
        for (int round = 0; round < 20; round++) {
            LocalDateTime s = base.plusDays(round);
            CountDownLatch gun = new CountDownLatch(1);
            AtomicInteger ok = new AtomicInteger();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 8; i++) {
                    final int offset = i * 5; // 10:00, 10:05, ... all overlap each other
                    pool.submit(() -> {
                        gun.await();
                        try {
                            appointmentService.scheduleAppointment(new Appointment(
                                    doctorId, "P" + offset, s.plusMinutes(offset), s.plusMinutes(offset + 45)));
                            ok.incrementAndGet();
                        } catch (RuntimeException expected) {
                            // conflict
                        }
                        return null;
                    });
                }
                gun.countDown();
            }
            assertEquals(1, ok.get(), "round " + round + ": overlapping slots were double-booked");
        }
    }
}