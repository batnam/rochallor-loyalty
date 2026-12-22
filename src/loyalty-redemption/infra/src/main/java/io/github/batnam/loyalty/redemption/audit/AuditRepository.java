package io.github.batnam.loyalty.redemption.audit;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

public interface AuditRepository extends JpaRepository<RedemptionAuditLog, Long> {

    /** Serialize writers before reading the latest entry, even on an empty table. */
    @Modifying
    @Query(value = "LOCK TABLE redemption_audit_log IN SHARE ROW EXCLUSIVE MODE", nativeQuery = true)
    void lockForAppend();

    /** Most recent row, to chain the next {@code prevHash} onto. */
    Optional<RedemptionAuditLog> findTopByOrderByAuditIdDesc();
}
