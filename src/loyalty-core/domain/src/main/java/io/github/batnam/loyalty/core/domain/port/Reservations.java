package io.github.batnam.loyalty.core.domain.port;

import io.github.batnam.loyalty.core.domain.reservation.Reservation;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Reservation transitions lock the reservation first, then the Member before changing availability. */
public interface Reservations {

    /** Insert a new HELD reservation, or persist a transition on an existing one. Returns the saved aggregate. */
    Reservation save(Reservation reservation);

    /** The reservation created under {@code idempotencyKey}, if any (the reserve idempotency gate). */
    Optional<Reservation> findByIdempotencyKey(String idempotencyKey);

    /** Serialize reserve and pre-dispatch cancellation even before a reservation exists. */
    void lockCashbackOrder(String key);
    boolean isFenced(String key);
    void fence(String key);

    /** Load a reservation under a pessimistic row lock for a commit/release transition. */
    Optional<Reservation> findForUpdate(long reservationId);

    /** Active holds plus any due points still awaiting the expiry posting. */
    long unavailablePoints(long memberId, Instant now);

    /** The part of this hold backed by each cohort, fixed when it was created. */
    Map<Long, Long> allocations(long reservationId);

    /** Up to {@code limit} HELD reservations whose TTL has elapsed (oldest first), for the sweeper. */
    List<Reservation> findExpiredHeld(Instant now, int limit);
}
