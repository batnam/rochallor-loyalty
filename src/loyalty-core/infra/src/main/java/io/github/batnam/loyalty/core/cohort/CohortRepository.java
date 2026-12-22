package io.github.batnam.loyalty.core.cohort;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface CohortRepository extends JpaRepository<PointCohort, Long> {

    @Query("""
            select c from PointCohort c where c.memberId = :member
              and c.originalAmount > c.consumedAmount + c.expiredAmount
            order by c.earnedAt, c.cohortId
            """)
    List<PointCohort> findOpen(@Param("member") long member);

    List<PointCohort> findByMemberIdAndProgramIdOrderByEarnedAtAsc(Long memberId, Long programId);

    List<PointCohort> findByMemberIdAndProgramIdAndExpiresAtAfterOrderByExpiresAtAsc(
            Long memberId, Long programId, Instant now);

    @Query(value = """
            select greatest(0, original.qualifying_delta + coalesce(sum(debit.qualifying_delta),0)
                     + coalesce((select qualifying_delta from closure_debit where entry_id = :entryId),0))::bigint
              from point_ledger original
              left join payment_clawback link on link.original_entry_id=original.entry_id
              left join point_ledger debit on debit.entry_id=link.reversed_entry_id
             where original.entry_id=:entryId group by original.entry_id
            """, nativeQuery = true)
    long qualifyingLeft(@Param("entryId") long entryId);

    /** Select IDs only. Read the actual amounts and allocations after locking each Member. */
    @Query(value = """
            select member_id from point_cohort
            where program_id = :program and expires_at <= :now and original_amount > consumed_amount + expired_amount
            union
            select c.member_id from expiry_conversion d join point_cohort c using (cohort_id)
            where d.program_id = :program and d.approved_at is not null and d.applied_at is null
              and d.effective_at <= :now
            order by member_id
            """, nativeQuery = true)
    List<Long> dueMembers(@Param("program") long program, @Param("now") Instant now);

    interface Due {
        long getCohortId();
        long getFree();
    }

    @Query(value = """
            select cohort_id as "cohortId", free from free_cohorts(:member, :now)
            where expires_at <= :now and free > 0 order by earned_at, cohort_id
            """, nativeQuery = true)
    List<Due> due(@Param("member") long member, @Param("now") Instant now);
}
