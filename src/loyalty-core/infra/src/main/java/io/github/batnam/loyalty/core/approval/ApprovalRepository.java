package io.github.batnam.loyalty.core.approval;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface ApprovalRepository extends JpaRepository<ApprovalRequest, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ApprovalRequest> findByApprovalRequestId(Long approvalRequestId);

    @Query(value =
            "select pg_advisory_xact_lock(hashtextextended(?1,0)) is null", nativeQuery = true)
    boolean lockSubmission(String identity);

    Optional<ApprovalRequest> findBySubmissionBankAndSubmissionKey(String bank, String key);

    interface ReviewBalance {
        Long getCohortId();
        long getQualifying();
        long getRedeemable();
    }

    /** Already spent points are recoverable, amounts refunded or due for expiry are not. */
    @Query(value = """
            select c.cohort_id as "cohortId",
                   greatest(0, l.qualifying_delta + coalesce(sum(r.qualifying_delta),0)
                       - coalesce(c.expired_amount,0) - coalesce(due.free,0)) as qualifying,
                   greatest(0, l.redeemable_delta + coalesce(sum(r.redeemable_delta),0)
                       - coalesce(c.expired_amount,0) - coalesce(due.free,0)) as redeemable
            from point_ledger l left join point_cohort c on c.entry_id=l.entry_id
            left join free_cohorts(l.member_id, statement_timestamp()) due
              on due.cohort_id=c.cohort_id and due.expires_at <= statement_timestamp()
            left join payment_clawback link on link.original_entry_id=l.entry_id
            left join point_ledger r on r.entry_id=link.reversed_entry_id
            where l.entry_id=?1 group by l.entry_id,c.cohort_id,due.free
            """, nativeQuery = true)
    ReviewBalance reviewBalance(long entryId);

    boolean existsByClosureReviewIdAndStatusNot(long closureReviewId, ApprovalStatus status);

    List<ApprovalRequest> findByStatusOrderByApprovalRequestIdDesc(ApprovalStatus status);
}
