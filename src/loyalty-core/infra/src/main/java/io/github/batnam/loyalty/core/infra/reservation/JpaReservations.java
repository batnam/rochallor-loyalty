package io.github.batnam.loyalty.core.infra.reservation;

import io.github.batnam.loyalty.core.domain.port.Reservations;
import io.github.batnam.loyalty.core.domain.reservation.Reservation;
import io.github.batnam.loyalty.core.reservation.PointReservation;
import io.github.batnam.loyalty.core.reservation.ReservationRepository;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * JPA-backed adapter for the {@link Reservations} port. New reservations are inserted;
 * transitions are applied to the row already locked by {@link #findForUpdate} (same transaction →
 * Hibernate L1 cache returns the managed, locked instance), so dirty-checking flushes the status.
 */
@Component
public class JpaReservations implements Reservations {

    private final ReservationRepository reservations;

    public JpaReservations(ReservationRepository reservations) {
        this.reservations = reservations;
    }

    @Override
    public Reservation save(Reservation r) {
        if (r.isNew()) {
            PointReservation saved = reservations.save(PointReservation.hold(
                    r.memberId(), r.programId(), r.points(), r.rewardId(), r.idempotencyKey(), r.heldUntil(), r.createdAt()));
            reservations.allocate(saved.getReservationId(), r.memberId(), r.points(), r.createdAt());
            return ReservationMapper.toDomain(saved);
        }
        PointReservation entity = reservations.findById(r.reservationId())
                .orElseThrow(() -> new IllegalStateException(
                        "reservation vanished mid-transaction id=" + r.reservationId()));
        switch (r.status()) {
            case RECONCILING -> entity.protectCashback();
            case COMMITTED -> entity.commit(r.externalRef());
            case RELEASED -> entity.release();
            case EXPIRED -> entity.expire();
            case HELD -> { /* no transition */ }
        }
        return ReservationMapper.toDomain(entity);
    }

    @Override
    public Optional<Reservation> findByIdempotencyKey(String idempotencyKey) {
        return reservations.findByIdempotencyKey(idempotencyKey).map(ReservationMapper::toDomain);
    }

    @Override
    public void lockCashbackOrder(String key) { reservations.lockCashbackOrder(key); }

    @Override
    public boolean isFenced(String key) { return reservations.isFenced(key); }

    @Override
    public void fence(String key) { reservations.fence(key); }

    @Override
    public Optional<Reservation> findForUpdate(long reservationId) {
        return reservations.findByIdForUpdate(reservationId).map(ReservationMapper::toDomain);
    }

    @Override
    public long unavailablePoints(long memberId, Instant now) {
        return reservations.unavailablePoints(memberId, now);
    }

    @Override
    public Map<Long, Long> allocations(long reservationId) {
        return reservations.allocations(reservationId).stream().collect(Collectors.toMap(
                ReservationRepository.Allocation::getCohortId, ReservationRepository.Allocation::getPoints));
    }

    @Override
    public List<Reservation> findExpiredHeld(Instant now, int limit) {
        return reservations.findExpiredHeld(now, Limit.of(limit)).stream()
                .map(ReservationMapper::toDomain)
                .toList();
    }
}
