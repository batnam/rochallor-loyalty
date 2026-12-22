package io.github.batnam.loyalty.redemption.saga;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.domain.Limit;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface SagaRepository extends JpaRepository<RedemptionSaga, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RedemptionSaga> findBySagaId(Long sagaId);

    @Query("select s.sagaId from RedemptionSaga s where s.cashback.nextCheck <= :now order by s.cashback.nextCheck")
    List<Long> dueCashback(@Param("now") Instant now, Limit limit);

    @Query("""
            select s from RedemptionSaga s where s.cashback.orderId is not null and s.sagaId > :after
                and s.status in ('RESERVED','RECONCILING') order by s.sagaId
            """)
    List<RedemptionSaga> unresolvedCashback(@Param("after") long after, Limit limit);

    List<RedemptionSaga> findByLateDeliveryAtNotNullAndSagaIdGreaterThanOrderBySagaId(long after, Limit limit);

    /** Resume Consumer correlates a partner outcome to its saga by the adapter's external ref. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select s from RedemptionSaga s where s.rewardTypeCode='THIRD_PARTY_VOUCHER'
                and s.externalRef=:ref and s.status <> 'COMMITTED'
            """)
    Optional<RedemptionSaga> findByExternalRef(@Param("ref") String externalRef);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RedemptionSaga> findByReservationId(Long reservationId);

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:scope, 113))", nativeQuery = true)
    int lockMemberCap(@Param("scope") String scope);

    /** In-flight orders hold a slot until released or failed, including during partner outages. */
    @Query("""
            select count(s) from RedemptionSaga s where s.memberId=:member and s.rewardId=:reward
             and s.status not in ('RELEASED','FAILED')
            """)
    int usedSlots(@Param("member") long member, @Param("reward") long reward);

    @Query("select s.sagaId from RedemptionSaga s where s.drawingParams is not null "
            + "and s.updatedAt <= :cutoff order by s.updatedAt, s.sagaId")
    List<Long> pendingDrawings(@Param("cutoff") Instant cutoff, Limit limit);
}
