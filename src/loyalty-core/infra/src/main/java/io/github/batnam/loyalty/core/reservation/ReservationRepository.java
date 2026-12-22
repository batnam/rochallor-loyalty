package io.github.batnam.loyalty.core.reservation;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface ReservationRepository extends JpaRepository<PointReservation, Long> {

    Optional<PointReservation> findByIdempotencyKey(String idempotencyKey);

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:key, 42))", nativeQuery = true)
    int lockCashbackOrder(@Param("key") String key);

    @Query(value = "select exists(select from cashback_reservation_fence where idempotency_key=:key)", nativeQuery = true)
    boolean isFenced(@Param("key") String key);

    @Modifying
    @Query(value = "insert into cashback_reservation_fence(idempotency_key) values (:key) on conflict do nothing",
            nativeQuery = true)
    void fence(@Param("key") String key);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from PointReservation r where r.reservationId = :id")
    Optional<PointReservation> findByIdForUpdate(@Param("id") Long id);

    /** Count each unavailable point once, even if its cohort is due while still held. */
    @Query(value = """
            select coalesce((select sum(points) from active_holds(:memberId, :now)), 0)
                 + coalesce((select sum(free) from free_cohorts(:memberId, :now) where expires_at <= :now), 0)
            """, nativeQuery = true)
    long unavailablePoints(@Param("memberId") long memberId, @Param("now") Instant now);

    @Modifying
    @Query(value = """
            insert into reservation_cohort(reservation_id, cohort_id, points)
            select :id, cohort_id, points from fifo_allocation(:memberId, :points, :now)
            """, nativeQuery = true)
    void allocate(@Param("id") long id, @Param("memberId") long memberId,
                  @Param("points") long points, @Param("now") Instant now);

    interface Allocation {
        long getCohortId();
        long getPoints();
    }

    @Query(value = """
            select cohort_id as "cohortId", points from reservation_cohort where reservation_id = :id
            """, nativeQuery = true)
    List<Allocation> allocations(@Param("id") long id);

    /** A batch of HELD reservations whose TTL has elapsed, for the sweeper. */
    @Query("""
            select r from PointReservation r
            where r.status = io.github.batnam.loyalty.core.reservation.ReservationStatus.HELD and r.heldUntil <= :now
            order by r.heldUntil asc
            """)
    List<PointReservation> findExpiredHeld(@Param("now") Instant now, Limit limit);
}
