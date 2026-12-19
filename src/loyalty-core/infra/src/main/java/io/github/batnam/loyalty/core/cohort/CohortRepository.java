package io.github.batnam.loyalty.core.cohort;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface CohortRepository extends JpaRepository<PointCohort, Long> {

    /** Oldest-first cohorts for a Member that still have points to consume (FIFO order). */
    List<PointCohort> findByMemberIdAndProgramIdOrderByEarnedAtAsc(Long memberId, Long programId);

    List<PointCohort> findByMemberIdAndProgramIdAndExpiresAtAfterOrderByExpiresAtAsc(
            Long memberId, Long programId, Instant now);

    @org.springframework.data.jpa.repository.Query(value = """
            select greatest(0, original.qualifying_delta + coalesce(sum(debit.qualifying_delta),0))::bigint
              from point_ledger original
              left join payment_clawback link on link.original_entry_id=original.entry_id
              left join point_ledger debit on debit.entry_id=link.reversed_entry_id
             where original.entry_id=:entryId group by original.entry_id
            """, nativeQuery = true)
    long qualifyingLeft(@org.springframework.data.repository.query.Param("entryId") long entryId);

    List<PointCohort> findByMemberIdAndProgramIdAndExpiresAtLessThanEqualOrderByEarnedAtAsc(
            Long memberId, Long programId, Instant cutoff);

    /** Expired-but-unconsumed cohorts across a Program, for the nightly Expiry Job. */
    List<PointCohort> findByProgramIdAndExpiresAtLessThanOrderByEarnedAtAsc(Long programId, Instant cutoff);
}
