package io.github.batnam.loyalty.core.ledger;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Append-only access to {@code point_ledger}. {@code save()} INSERTs only — the {@code @Immutable}
 * entity + DB trigger guarantee no UPDATE/DELETE. The Ledger Service is the single writer (P5).
 */
public interface LedgerRepository extends JpaRepository<PointLedgerEntry, Long> {

    record HistoryItem(Long programId, String programCode, Long entryId, EntryType entryType,
                       long qualifyingDelta, long redeemableDelta, String sourceRef, String reason,
                       Instant createdAt, Instant expiresAt, String makerUserId, String checkerUserId) {}

    @Query("""
            select e.programId, p.programCode, e.entryId, e.entryType, e.qualifyingDelta, e.redeemableDelta,
                   e.sourceRef, e.reason, e.createdAt, c.expiresAt, a.requestedBy, a.decidedBy
            from PointLedgerEntry e
            join Program p on p.programId = e.programId
            left join PointCohort c on c.entryId = e.entryId
            left join ApprovalRequest a on a.approvalRequestId = e.approvalRequestId
            where e.memberId = :member and e.programId = :program and e.entryId < :before
            order by e.entryId desc
            """)
    List<HistoryItem> history(@Param("member") long member, @Param("program") long program,
                              @Param("before") long before, Limit limit);

    /** Idempotency probe: {@code (sourceRef, entryType)} is unique. */
    Optional<PointLedgerEntry> findBySourceRefAndEntryType(String sourceRef, EntryType entryType);

    // Strip only the final rule suffix. Bank event ids may contain colons or SQL wildcard characters.
    @Query(value = """
            SELECT l.* FROM point_ledger l JOIN member m ON m.member_id = l.member_id
            WHERE l.entry_type = 'Earned' AND m.customer_id = :customerId
              AND l.source_ref LIKE '%:%'
              AND regexp_replace(l.source_ref, ':[^:]+$', '') = :eventId
            ORDER BY l.entry_id
            """, nativeQuery = true)
    List<PointLedgerEntry> findEarnedBySourceEvent(@Param("eventId") String eventId,
                                                  @Param("customerId") long customerId);

    /**
     * Windowed Qualifying Balance: {@code SUM(qualifyingDelta)} over this Member's Ledger for the
     * Program, restricted to entries at/after {@code since} (CONTEXT.md "Qualifying Metric" —
     * {@code ROLLING_12_MONTHS}/{@code CALENDAR_YEAR}). Falls back to {@code createdAt} when
     * {@code occurredAt} is null. {@code COALESCE(SUM(...),0)} so an empty window yields 0.
     */
    // Expiring an out-of-window earn must not debit the current tier window a second time.
    // Partial expirations append the previous expired amount to expiry-cohort-{id}.
    @Query(value = """
            select coalesce(sum(e.qualifying_delta),0) from point_ledger e
             where e.member_id=:memberId and e.program_id=:programId
               and coalesce(e.occurred_at,e.created_at)>=:since
               and (e.entry_type<>'Expired' or not exists (
                   select 1 from point_cohort c where c.member_id=e.member_id and c.earned_at<:since
                     and e.source_ref like 'expiry-cohort-%'
                     and cast(c.cohort_id as text)=split_part(e.source_ref,'-',3)))
            """, nativeQuery = true)
    long sumQualifyingSince(@Param("memberId") long memberId, @Param("programId") long programId,
                            @Param("since") Instant since);
}
