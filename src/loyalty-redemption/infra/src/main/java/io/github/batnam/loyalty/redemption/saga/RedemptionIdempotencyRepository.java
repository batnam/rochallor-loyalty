package io.github.batnam.loyalty.redemption.saga;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RedemptionIdempotencyRepository extends JpaRepository<RedemptionIdempotency, String> {
    RedemptionIdempotency findBySagaId(long sagaId);

    // A row lock cannot protect a key before its first insert. This lock ends with the short claim transaction.
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:key, 0))", nativeQuery = true)
    int lockKey(@Param("key") String key);
}
