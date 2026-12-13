# Real-Time Appointment Scheduling Engine

A Spring Boot (Java 21) backend service for clinic appointment scheduling, designed to handle real-time arrival updates (ETAs) and minimize doctor idle time while maintaining strict thread safety and data consistency.

> **Interactive API Documentation:** Built-in Swagger UI is available locally at `/swagger-ui/index.html` for testing all REST endpoints.

---

## 🎯 Problem & Core Constraints

Standard scheduling systems treat appointments as rigid blocks. When a patient is delayed or arrives early, static schedules either leave the doctor idle or create a domino effect of delays for subsequent patients.

This engine dynamically recalculates the active schedule window upon receiving real-time ETA updates, while enforcing two strict rules:
* **Punctuality Protection:** A patient who arrives on time (or early) is never pushed past their originally scheduled slot (`actualStart <= originalStart`).
* **Physical Availability:** An appointment is never moved earlier than the patient's actual check-in / reported arrival time (`actualStart >= max(currentTime, reportedEta)`).

---

## 🧠 Architecture & Technical Design

### 1. Dynamic Window Optimization (`RealTimeEtaOptimizer`)
Rather than performing simple 1-to-1 slot swaps, the optimizer evaluates combinations of valid schedules within the active time window around the updated appointment:
* **Gap Utilization:** If a delayed patient leaves an open gap and a subsequent patient checks in early enough to fit into that gap without delaying anyone else, the engine reorders them to eliminate doctor idle time.
* **Delay Handling & Waitlist Overflow:** Minor delays are absorbed where possible without violating punctual patients' slots. If a severe delay cannot fit into the window without breaking scheduling rules, the appointment is safely moved to a prioritized waitlist so the rest of the schedule stays on track.

### 2. Prioritized Waitlist (`PriorityQueue`)
Waiting patients are managed in a priority heap ordered by clinical urgency and waiting time. To keep heap ordering consistent without re-indexing the entire queue as time passes, priority scores are anchored to a deterministic baseline offset.

### 3. Two-Layer Overlap Prevention
To prevent double-booking when concurrent requests target the same time window:
* **In-Memory Check (AVL Interval Tree):** Before writing to the database, existing appointments for the doctor are loaded into a self-balancing AVL Interval Tree to detect overlapping intervals in $O(\log N)$ time.
* **Database Constraint (`@UniqueConstraint`):** A composite unique index on `(doctorId, startTime)` acts as a database-level safeguard against concurrent race conditions, returning an `HTTP 409 Conflict` if a duplicate slot is attempted.

### 4. Per-Doctor Concurrency Control (Lock Striping)
Instead of a global lock that blocks the entire application, the service maintains a `ConcurrentHashMap<Long, ReentrantLock>` with fair locks (`fair = true`) per doctor:
* Requests for different doctors execute in parallel.
* Requests for the same doctor are serialized, acquiring the lock **before** the database transaction begins and releasing it only **after** the transaction commits. This prevents stale reads between concurrent threads.

### 5. Transactional Two-Phase Slot Updates
When reordering multiple appointments within a single `@Transactional` boundary, updating start times directly can trigger transient unique-constraint collisions on `(doctorId, startTime)`. To avoid this, updates execute in two flushed phases:
1. **Park:** Moved appointments are temporarily shifted to a far-future offset and flushed to the database.
2. **Commit Final Times:** Final optimized timestamps are written and flushed cleanly.

In-memory state (`waitlistMap` and live ETA tracking) is mutated only after the database transaction succeeds, ensuring consistency on rollback.

---

## 🚀 REST API Endpoints

| Method | Endpoint | Description |
| :--- | :--- | :--- |
| `POST` | `/api/appointments` | Book a new appointment (validates overlaps via IntervalTree & DB constraint) |
| `GET` | `/api/appointments` | Retrieve all scheduled appointments |
| `POST` | `/api/appointments/{id}/eta` | Report a patient's live ETA (early or delayed) and re-optimize the window |
| `POST` | `/api/appointments/waitlist` | Add a patient to a doctor's prioritized waitlist |
| `DELETE` | `/api/appointments/{id}` | Cancel an appointment and auto-assign the slot to the top waitlisted patient |

---

## 🧪 Testing

The project includes 36 automated tests covering scheduling edge cases, AVL tree rotations, waitlist priority ordering, and multi-threaded concurrency scenarios.

```bash
./mvnw test
