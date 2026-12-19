package io.github.batnam.loyalty.core.job;

import io.github.batnam.loyalty.core.approval.ExpiryConversions;
import io.github.batnam.loyalty.core.cohort.CohortRepository;
import io.github.batnam.loyalty.core.cohort.PointCohort;
import io.github.batnam.loyalty.core.ledger.LedgerService;
import io.github.batnam.loyalty.core.member.MemberRepository;
import io.github.batnam.loyalty.core.reservation.ReservationRepository;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * Per-Program expiry work, isolated in its own transaction so the Postgres advisory lock keyed by
 * {@code programId} is held for the duration (L3 §3.3 — belt-and-braces with ShedLock: ShedLock gives
 * one pod per tick, the advisory lock gives no two transactions on the same Program). Writes one
 * {@code Expired} Ledger entry per unconsumed expired cohort; cohorts are idempotency-keyed by id.
 */
@Component
public class ProgramExpiryProcessor {

    private static final Logger log = LoggerFactory.getLogger(ProgramExpiryProcessor.class);

    private final ReservationRepository reservations;
    private final ExpiryConversions conversions;
    private final CohortRepository cohorts;
    private final LedgerService ledger;
    private final MemberRepository members;
    private final EntityManager em;

    public ProgramExpiryProcessor(CohortRepository cohorts, LedgerService ledger, EntityManager em, MemberRepository members,
                                  ExpiryConversions conversions, ReservationRepository reservations) {
        this.reservations = reservations;
        this.conversions = conversions;
        this.members = members;
        this.cohorts = cohorts;
        this.ledger = ledger;
        this.em = em;
    }

    @Transactional
    public int expireProgram(long programId, Instant now) {
        Boolean acquired = (Boolean) em
                .createNativeQuery("select pg_try_advisory_xact_lock(:pid)")
                .setParameter("pid", programId)
                .getSingleResult();
        if (Boolean.FALSE.equals(acquired)) {
            log.debug("programId={} expiry skipped — advisory lock held elsewhere", programId);
            return 0;
        }

        conversions.applyDue(programId, now, null);
        return expire(programId, now, cohorts.findByProgramIdAndExpiresAtLessThanOrderByEarnedAtAsc(programId, now));
    }

    @Transactional
    public void expireOnReturn(long programId, long memberId, Instant now) {
        conversions.applyDue(programId, now, memberId);
        expire(programId, now, cohorts.findByMemberIdAndProgramIdAndExpiresAtLessThanEqualOrderByEarnedAtAsc(
                memberId, programId, now));
    }

    private int expire(long programId, Instant now, List<PointCohort> expiredCohorts) {
        int expiredCount = 0;
        for (PointCohort c : expiredCohorts) {
            // The scan may predate a concurrent redemption or refund. Re-read under its member lock.
            if (c.remaining() <= 0) continue;
            var member = members.findByIdForUpdate(c.getMemberId()).orElseThrow();
            em.refresh(c);
            long held = reservations.sumActiveHeld(c.getMemberId(), now);
            long remaining = c.remaining();
            if (held > 0) remaining = Math.min(remaining, Math.max(0, member.getRedeemableBalance()) - held);
            if (remaining <= 0) continue;
            long previous = c.getExpiredAmount();
            long qualifying = Math.min(remaining, Math.max(0, cohorts.qualifyingLeft(c.getEntryId()) - previous));
            c.expire(remaining);
            cohorts.save(c);
            String ref = "expiry-cohort-" + c.getCohortId() + (previous == 0 ? "" : "-" + previous);
            ledger.appendExpired(c.getMemberId(), programId, qualifying, remaining, ref);
            expiredCount++;
        }
        if (expiredCount > 0) log.info("expired {} cohort(s) for programId={}", expiredCount, programId);
        return expiredCount;
    }
}
