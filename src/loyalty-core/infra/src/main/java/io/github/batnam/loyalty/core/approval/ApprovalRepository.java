package io.github.batnam.loyalty.core.approval;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.List;
import java.util.Optional;

public interface ApprovalRepository extends JpaRepository<ApprovalRequest, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ApprovalRequest> findByApprovalRequestId(Long approvalRequestId);

    @org.springframework.data.jpa.repository.Query(value =
            "select pg_advisory_xact_lock(hashtextextended(?1,0)) is null", nativeQuery = true)
    boolean lockSubmission(String identity);

    Optional<ApprovalRequest> findBySubmissionBankAndSubmissionKey(String bank, String key);

    List<ApprovalRequest> findByStatusOrderByApprovalRequestIdDesc(ApprovalStatus status);
}
