package io.github.batnam.loyalty.core.member;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface MemberRepository extends JpaRepository<Member, Long> {

    Optional<Member> findByProgramIdAndCustomerId(Long programId, Long customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Member m where m.programId = :program and m.customerId = :customer")
    Optional<Member> findForEnrollment(@Param("program") long program, @Param("customer") long customer);

    interface EarnTarget {
        Long getMemberId();
        Long getProgramId();
        String getTierCode();
        Instant getActiveSince();
    }

    @Query(value = """
            select m.* from member m join membership_history h using(member_id)
              left join deployment_identity d on d.singleton
              left join deployment_program p on p.program_id=m.program_id
              where m.customer_id=:customerId and m.enrolled_at<=:at and h.legacy_baseline and h.observed_at>:at
                and (d.bank_id is null or p.effective_from <=
                    cast((cast(:at as timestamptz) at time zone d.business_zone) as date))
            """, nativeQuery = true)
    List<Member> historyGaps(@Param("customerId") long customerId, @Param("at") Instant at);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            insert into late_member_closure(member_id,closed_from) values(:id,:at)
            on conflict(member_id,closed_from) do nothing
            """, nativeQuery = true)
    int recordClosure(@Param("id") long id, @Param("at") Instant at);

    @Query(value = """
            select tier_code from membership_history where member_id=:id and observed_at<=:at
            order by observed_at desc, id desc limit 1
            """, nativeQuery = true)
    String tierAt(@Param("id") long id, @Param("at") Instant at);

    interface Enrollment {
        String getPrior();
        Long getMemberId();
        String getTierCode();
        Instant getJoinedAt();
    }

    // Only the first transition after purchase can establish a new entitlement.
    @Query(value = """
            select case when exists(select 1 from late_member_closure c where c.member_id=m.member_id
                                  and :at between c.closed_from and c.recorded_at) then 'CLOSED'
                        when n.legacy_baseline then 'UNKNOWN'
                        else coalesce(h.status, 'FIRST') end as prior,
                   m.member_id as "memberId", n.tier_code as "tierCode",
                   case when n.status='ACTIVE' then n.observed_at end as "joinedAt"
              from program p
              left join member m on m.program_id=p.program_id and m.customer_id=:customer
              left join deployment_identity d on d.singleton
              left join deployment_program dp on dp.program_id=p.program_id
              left join lateral (
                  select status from membership_history where member_id=m.member_id and observed_at<=:at
                   order by observed_at desc,id desc limit 1
              ) h on true
              left join lateral (
                  select status, tier_code, observed_at, legacy_baseline from membership_history
                   where member_id=m.member_id and observed_at>:at order by observed_at,id limit 1
              ) n on true
              where p.program_id=:program and (d.bank_id is null or dp.effective_from <=
                cast((cast(:at as timestamptz) at time zone d.business_zone) as date))
            """, nativeQuery = true)
    Optional<Enrollment> enrollment(@Param("customer") long customer, @Param("program") long program,
                                    @Param("at") Instant at);

    // Select the last state first. Filtering ACTIVE inside the lateral query would resurrect opted-out members.
    @Query(value = """
            select m.member_id as "memberId", m.program_id as "programId", h.tier_code as "tierCode",
                   (select min(a.observed_at) from membership_history a
                     where a.member_id=m.member_id and a.status='ACTIVE' and a.observed_at<=:at
                       and a.id>coalesce((select max(z.id) from membership_history z where z.member_id=m.member_id
                           and z.status<>'ACTIVE' and z.observed_at<=:at),0)) as "activeSince"
              from member m
              join lateral (
                  select status, tier_code from membership_history
                   where member_id=m.member_id and observed_at<=:at
                   order by observed_at desc, id desc limit 1
              ) h on h.status='ACTIVE'
              left join deployment_identity d on d.singleton
              left join deployment_program p on p.program_id=m.program_id
             where m.customer_id=:customerId and (d.bank_id is null
                or p.effective_from <= cast((cast(:at as timestamptz) at time zone d.business_zone) as date))
               and not exists(select 1 from late_member_closure c
                   where c.member_id=m.member_id and :at between c.closed_from and c.recorded_at)
             order by m.program_id
            """, nativeQuery = true)
    List<EarnTarget> activeAt(@Param("customerId") long customerId, @Param("at") Instant at);

    List<Member> findByCustomerId(Long customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Member m where m.customerId = :customerId order by m.memberId")
    List<Member> findForClosure(@Param("customerId") long customerId);

    /** ACTIVE Members of a Program — the set the {@code TierReevaluationJob} re-tiers nightly. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Member m where m.programId = :programId and m.status = "
            + "io.github.batnam.loyalty.core.member.MemberStatus.ACTIVE and m.memberId > :after order by m.memberId")
    List<Member> findActiveByProgramId(@Param("programId") Long programId, @Param("after") long after, Limit limit);

    /**
     * ACTIVE Members of a Program whose accepted T&Cs version is behind {@code currentVersion} (or
     * never accepted) — the candidate set the {@code TcsGraceJob} sweeps for grace-window expiry.
     */
    @Query("select m.memberId from Member m where m.programId = :programId and m.status = "
            + "io.github.batnam.loyalty.core.member.MemberStatus.ACTIVE "
            + "and (m.tcsVersionAccepted is null or m.tcsVersionAccepted <> :currentVersion)")
    List<Long> findActiveIdsBehindTcs(@Param("programId") Long programId,
                                      @Param("currentVersion") int currentVersion);

    /**
     * Pessimistic row lock for the write path: a balance-affecting Ledger insert loads the Member
     * {@code FOR UPDATE} so concurrent earns/commits on the same Member serialise (the single-writer
     * invariant on balance columns is otherwise racy under multi-pod).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Member m where m.memberId = :memberId")
    Optional<Member> findByIdForUpdate(@Param("memberId") Long memberId);
}
