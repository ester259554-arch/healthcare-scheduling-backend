package com.example.demo.service;

import com.example.demo.exception.AppointmentNotFoundException;
import com.example.demo.exception.SchedulingConflictException;
import com.example.demo.model.Appointment;
import com.example.demo.model.WaitlistEntry;
import com.example.demo.repository.AppointmentRepository;
import com.example.demo.util.IntervalTree;
import com.example.demo.util.RealTimeEtaOptimizer;
import com.example.demo.util.RealTimeEtaOptimizer.RescheduledSlot;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Scheduling application service.
 *
 * <h2>Concurrency model: per-doctor lock striping + "lock wraps transaction"</h2>
 * Each doctor owns a fair {@link ReentrantLock}. Operations on different doctors run fully in
 * parallel; operations on the same doctor are serialised.
 * <p>
 * Crucially the lock is acquired <b>before</b> the database transaction starts and released only
 * <b>after</b> it commits ({@code lock -> begin -> work -> commit -> unlock}). Combining
 * {@code @Transactional} with {@code synchronized}/{@code lock()} inside the method gets this
 * backwards: the lock is released while the transaction is still uncommitted, so a second thread
 * can read stale data and double-book an overlapping (not identical) slot - which the
 * {@code (doctorId, startTime)} unique constraint cannot catch.
 * The unique constraint remains as a second line of defence for multi-instance deployments.
 *
 * <h2>In-memory state is mutated only after commit</h2>
 * The waitlist ({@link PriorityQueue} per doctor) and live ETA map are not transactional. They are
 * therefore changed only once the database commit succeeded, so a rollback can never lose a
 * waiting patient or leave a ghost entry.
 */
@Service
public class AppointmentService {

    /** Window examined by the ETA optimizer around the reporting patient's slot. */
    static final int WINDOW_MINUTES_BEFORE = 30;
    static final int WINDOW_MINUTES_AFTER = 120;
    /** Used when no appointment exists after the window. */
    static final int DEFAULT_BOUNDARY_PADDING_MINUTES = 60;
    /** Offset used to park moved appointments while swapping (avoids unique-key collisions). */
    private static final int PARKING_OFFSET_YEARS = 100;

    private final AppointmentRepository appointmentRepository;
    private final TransactionOperations tx;
    private final Clock clock;
    private final RealTimeEtaOptimizer etaOptimizer = new RealTimeEtaOptimizer();

    private final Map<Long, ReentrantLock> doctorLocks = new ConcurrentHashMap<>();
    private final Map<Long, PriorityQueue<WaitlistEntry>> waitlistMap = new ConcurrentHashMap<>();
    private final Map<Long, Map<Long, LocalDateTime>> liveDoctorEtas = new ConcurrentHashMap<>();

    @Autowired
    public AppointmentService(AppointmentRepository appointmentRepository,
                              PlatformTransactionManager transactionManager) {
        this(appointmentRepository, new TransactionTemplate(transactionManager), Clock.systemDefaultZone());
    }

    /** Test-friendly constructor (e.g. {@code TransactionOperations.withoutTransaction()}, fixed clock). */
    public AppointmentService(AppointmentRepository appointmentRepository,
                              TransactionOperations tx,
                              Clock clock) {
        this.appointmentRepository = Objects.requireNonNull(appointmentRepository);
        this.tx = Objects.requireNonNull(tx);
        this.clock = Objects.requireNonNull(clock);
    }

    // ================================================================== booking

    /**
     * Books a new appointment after an O(log n) conflict check in an {@link IntervalTree}.
     *
     * @throws IllegalArgumentException    invalid input (missing fields, start &ge; end)
     * @throws SchedulingConflictException the slot overlaps an existing appointment
     */
    public Appointment scheduleAppointment(Appointment newAppointment) {
        validateNewAppointment(newAppointment);
        newAppointment.setId(null); // a client must never be able to overwrite an existing row via POST

        return withDoctorLock(newAppointment.getDoctorId(), () -> tx.execute(status -> {
            IntervalTree tree = buildTree(appointmentRepository.findByDoctorId(newAppointment.getDoctorId()));
            IntervalTree.IntervalNode conflict =
                    tree.findOverlap(newAppointment.getStartTime(), newAppointment.getEndTime());
            if (conflict != null) {
                throw new SchedulingConflictException(conflict.appointmentId, conflict.start, conflict.end,
                        newAppointment.getStartTime(), newAppointment.getEndTime());
            }
            return appointmentRepository.save(newAppointment);
        }));
    }

    public List<Appointment> getAllAppointments() {
        return appointmentRepository.findAll();
    }

    // ================================================================== waitlist

    /**
     * Adds a patient to the doctor's priority waitlist.
     *
     * @throws IllegalStateException if an entry with the same id is already waiting for this doctor
     */
    public void addToWaitlist(WaitlistEntry entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        withDoctorLock(entry.getDoctorId(), () -> {
            enqueue(entry);
            return null;
        });
    }

    public int getWaitlistSize(Long doctorId) {
        return withDoctorLock(doctorId, () -> {
            PriorityQueue<WaitlistEntry> q = waitlistMap.get(doctorId);
            return q == null ? 0 : q.size();
        });
    }

    /** Snapshot of the waitlist in priority order (highest priority first). */
    public List<WaitlistEntry> getWaitlist(Long doctorId) {
        return withDoctorLock(doctorId, () -> {
            PriorityQueue<WaitlistEntry> q = waitlistMap.get(doctorId);
            if (q == null) return List.of();
            List<WaitlistEntry> copy = new ArrayList<>(q);
            copy.sort(Comparator.naturalOrder());
            return List.copyOf(copy);
        });
    }

    // ================================================================== cancellation

    /**
     * Cancels an appointment and, if the freed slot is still in the future, hands it to the
     * highest-priority waiting patient.
     * <p>
     * The waiting patient is only <b>peeked</b> during the transaction and <b>removed</b> after the
     * commit succeeded - if saving fails, the patient keeps their place in the queue.
     *
     * @return the newly created appointment for the waitlisted patient, if any
     * @throws AppointmentNotFoundException if the id does not exist
     */
    public Optional<Appointment> cancelAppointment(Long appointmentId) {
        Objects.requireNonNull(appointmentId, "appointmentId must not be null");
        Long doctorId = appointmentRepository.findById(appointmentId)
                .map(Appointment::getDoctorId)
                .orElseThrow(() -> new AppointmentNotFoundException(appointmentId));

        return withDoctorLock(doctorId, () -> {
            PriorityQueue<WaitlistEntry> queue = waitlistMap.get(doctorId);
            WaitlistEntry[] promoted = new WaitlistEntry[1];

            Optional<Appointment> result = tx.execute(status -> {
                // Re-read under the lock: another thread may have cancelled it meanwhile.
                Appointment cancelled = appointmentRepository.findById(appointmentId)
                        .orElseThrow(() -> new AppointmentNotFoundException(appointmentId));
                LocalDateTime start = cancelled.getStartTime();
                LocalDateTime end = cancelled.getEndTime();

                appointmentRepository.delete(cancelled);
                appointmentRepository.flush(); // physically free the unique (doctorId, startTime) key

                boolean slotStillUseful = start.isAfter(LocalDateTime.now(clock));
                if (!slotStillUseful || queue == null || queue.isEmpty()) {
                    return Optional.<Appointment>empty();
                }
                WaitlistEntry next = queue.peek();
                promoted[0] = next;
                return Optional.of(appointmentRepository.save(
                        new Appointment(doctorId, next.getPatientName(), start, end)));
            });

            // Commit succeeded -> now it is safe to mutate in-memory state.
            if (promoted[0] != null) {
                queue.remove(promoted[0]);
            }
            Map<Long, LocalDateTime> etas = liveDoctorEtas.get(doctorId);
            if (etas != null) etas.remove(appointmentId);
            return result;
        });
    }

    // ================================================================== real-time ETA

    /**
     * Records a patient's ETA and re-optimises the doctor's surrounding window
     * (see {@link RealTimeEtaOptimizer} for the algorithm).
     *
     * <p>Persisting a permutation of start times under a {@code (doctorId, startTime)} unique key
     * needs two phases: (A) park every moved row at a unique far-future time and flush, then
     * (B) write the final times. Otherwise swapping two slots would transiently violate the key.
     *
     * @param urgencyIfWaitlisted urgency (1-5) used if the patient overflows to the waitlist
     */
    public List<RescheduledSlot> reportPatientEta(Long appointmentId,
                                                  LocalDateTime estimatedArrival,
                                                  int urgencyIfWaitlisted) {
        Objects.requireNonNull(appointmentId, "appointmentId must not be null");
        if (estimatedArrival == null) {
            throw new IllegalArgumentException("estimatedArrival is required");
        }
        if (urgencyIfWaitlisted < WaitlistEntry.MIN_URGENCY || urgencyIfWaitlisted > WaitlistEntry.MAX_URGENCY) {
            throw new IllegalArgumentException("urgencyIfWaitlisted must be between "
                    + WaitlistEntry.MIN_URGENCY + " and " + WaitlistEntry.MAX_URGENCY);
        }
        Long doctorId = appointmentRepository.findById(appointmentId)
                .map(Appointment::getDoctorId)
                .orElseThrow(() -> new AppointmentNotFoundException(appointmentId));

        return withDoctorLock(doctorId, () -> {
            Map<Long, LocalDateTime> liveEtas = liveDoctorEtas.computeIfAbsent(doctorId, k -> new ConcurrentHashMap<>());
            Map<Long, LocalDateTime> etas = new HashMap<>(liveEtas);
            etas.put(appointmentId, estimatedArrival);
            List<WaitlistEntry> overflow = new ArrayList<>();

            List<RescheduledSlot> plan = tx.execute(status -> {
                Appointment target = appointmentRepository.findById(appointmentId)
                        .orElseThrow(() -> new AppointmentNotFoundException(appointmentId));

                LocalDateTime windowStart = target.getStartTime().minusMinutes(WINDOW_MINUTES_BEFORE);
                LocalDateTime windowEnd = target.getStartTime().plusMinutes(WINDOW_MINUTES_AFTER);

                List<Appointment> all = appointmentRepository.findByDoctorId(doctorId);
                List<Appointment> window = all.stream()
                        .filter(a -> !a.getStartTime().isBefore(windowStart) && a.getStartTime().isBefore(windowEnd))
                        .sorted(Comparator.comparing(Appointment::getStartTime))
                        .toList();

                LocalDateTime hardBoundary = all.stream()
                        .map(Appointment::getStartTime)
                        .filter(t -> !t.isBefore(windowEnd))
                        .min(LocalDateTime::compareTo)
                        .orElse(windowEnd.plusMinutes(DEFAULT_BOUNDARY_PADDING_MINUTES));

                List<RescheduledSlot> optimized = etaOptimizer.optimizeWindow(window, etas, hardBoundary);

                // Phase A: delete overflowing rows, park moved rows on unique far-future keys.
                int parkingIndex = 0;
                for (RescheduledSlot slot : optimized) {
                    Appointment app = slot.appointment();
                    if (slot.wasMovedToWaitlist()) {
                        appointmentRepository.delete(app);
                        overflow.add(new WaitlistEntry(app.getId(), doctorId, app.getPatientName(),
                                urgencyIfWaitlisted, LocalDateTime.now(clock)));
                    } else if (slot.isChanged()) {
                        app.setStartTime(slot.oldStart().plusYears(PARKING_OFFSET_YEARS).plusMinutes(parkingIndex));
                        app.setEndTime(slot.oldEnd().plusYears(PARKING_OFFSET_YEARS).plusMinutes(parkingIndex));
                        parkingIndex++;
                        appointmentRepository.save(app);
                    }
                }
                appointmentRepository.flush();

                // Phase B: write final times.
                for (RescheduledSlot slot : optimized) {
                    if (!slot.wasMovedToWaitlist() && slot.isChanged()) {
                        Appointment app = slot.appointment();
                        app.setStartTime(slot.newStart());
                        app.setEndTime(slot.newEnd());
                        appointmentRepository.save(app);
                    }
                }
                appointmentRepository.flush();
                return optimized;
            });

            // Commit succeeded -> publish in-memory state.
            liveEtas.put(appointmentId, estimatedArrival);
            for (WaitlistEntry entry : overflow) {
                liveEtas.remove(entry.getId());
                enqueue(entry);
            }
            return plan;
        });
    }

    // ================================================================== helpers

    private static void validateNewAppointment(Appointment a) {
        if (a == null) throw new IllegalArgumentException("Appointment body is required");
        if (a.getDoctorId() == null) throw new IllegalArgumentException("doctorId is required");
        if (a.getPatientName() == null || a.getPatientName().isBlank()) {
            throw new IllegalArgumentException("patientName is required");
        }
        if (a.getStartTime() == null || a.getEndTime() == null) {
            throw new IllegalArgumentException("startTime and endTime are required");
        }
        if (!a.getStartTime().isBefore(a.getEndTime())) {
            throw new IllegalArgumentException("startTime must be before endTime");
        }
    }

    private static IntervalTree buildTree(List<Appointment> appointments) {
        IntervalTree tree = new IntervalTree();
        for (Appointment app : appointments) {
            tree.insert(app.getId(), app.getStartTime(), app.getEndTime());
        }
        return tree;
    }

    /** Must be called while holding the doctor's lock. */
    private void enqueue(WaitlistEntry entry) {
        PriorityQueue<WaitlistEntry> q = waitlistMap.computeIfAbsent(entry.getDoctorId(), k -> new PriorityQueue<>());
        if (entry.getId() != null && q.stream().anyMatch(e -> entry.getId().equals(e.getId()))) {
            throw new IllegalStateException("Patient " + entry.getId() + " is already on the waitlist");
        }
        q.offer(entry);
    }

    private <T> T withDoctorLock(Long doctorId, Supplier<T> action) {
        if (doctorId == null) throw new IllegalArgumentException("doctorId is required");
        ReentrantLock lock = doctorLocks.computeIfAbsent(doctorId, k -> new ReentrantLock(true));
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }
}
