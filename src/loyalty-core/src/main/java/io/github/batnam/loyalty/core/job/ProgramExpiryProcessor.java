package io.github.batnam.loyalty.core.job;

import io.github.batnam.loyalty.core.approval.ExpiryConversions;
import io.github.batnam.loyalty.core.cohort.CohortRepository;
import io.github.batnam.loyalty.core.cohort.PointCohort;
import io.github.batnam.loyalty.core.ledger.LedgerService;
import io.github.batnam.loyalty.core.member.MemberRepository;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Per-Program expiry work, isolated in its own transaction so the Postgres advisory lock keyed by
 * {@code programId} is held for the duration (L3 §3.3 — belt-and-braces with ShedLock: ShedLock gives
 * one pod per tick, the advisory lock gives no two transactions on the same Program). Uses the cohort ID and
 * the previously expired amount to identify each partial expiry.
 */
@Component
public class ProgramExpiryProcessor {

    private static final Logger log = LoggerFactory.getLogger(ProgramExpiryProcessor.class);

    private final ExpiryConversions conversions;
    private final CohortRepository cohorts;
    private final LedgerService ledger;
    private final MemberRepository members;
    private final EntityManager em;

    public ProgramExpiryProcessor(CohortRepository cohorts, LedgerService ledger, EntityManager em, MemberRepository members,
                                  ExpiryConversions conversions) {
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

        int count = 0;
        for (long memberId : cohorts.dueMembers(programId, now)) {
            count += expireForMember(programId, memberId, now);
        }
        if (count > 0) log.info("expired {} cohort(s) for programId={}", count, programId);
        return count;
    }

    @Transactional
    public int expireForMember(long programId, long memberId, Instant now) {
        members.findByIdForUpdate(memberId).filter(m -> m.getProgramId() == programId).orElseThrow();
        conversions.applyDue(programId, now, memberId);
        var due = cohorts.due(memberId, now);
        for (var part : due) {
            PointCohort c = cohorts.findById(part.getCohortId()).orElseThrow();
            long remaining = part.getFree();
            long previous = c.getExpiredAmount();
            long qualifying = Math.min(remaining, Math.max(0, cohorts.qualifyingLeft(c.getEntryId()) - previous));
            c.expire(remaining);
            cohorts.save(c);
            String ref = "expiry-cohort-" + c.getCohortId() + (previous == 0 ? "" : "-" + previous);
            ledger.appendExpired(c.getMemberId(), programId, qualifying, remaining, ref);
        }
        return due.size();
    }
}
