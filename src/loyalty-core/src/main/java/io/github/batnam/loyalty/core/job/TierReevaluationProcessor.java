package io.github.batnam.loyalty.core.job;

import io.github.batnam.loyalty.core.member.Member;
import io.github.batnam.loyalty.core.member.MemberRepository;
import io.github.batnam.loyalty.core.program.TierAuthority;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.data.domain.Limit;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;

/**
 * Re-evaluate in member ID order, releasing locks between batches. Each batch uses the
 * same advisory lock as {@link ProgramExpiryProcessor}. For each
 * ACTIVE Member it recomputes {@code current_tier_code} from the <i>windowed</i> Qualifying Balance via
 * the shared {@link TierAuthority} — the same authority the post-write path uses — picking up points
 * that have aged out of the window (CONTEXT.md "Qualifying Metric").
 */
@Component
public class TierReevaluationProcessor {

    private static final Logger log = LoggerFactory.getLogger(TierReevaluationProcessor.class);

    private static final int BATCH_SIZE = 100;
    private final TransactionOperations transactions;
    private final MemberRepository members;
    private final TierAuthority tierAuthority;
    private final EntityManager em;

    public TierReevaluationProcessor(MemberRepository members, TierAuthority tierAuthority,
                                     EntityManager em, TransactionOperations transactions) {
        this.transactions = transactions;
        this.members = members;
        this.tierAuthority = tierAuthority;
        this.em = em;
    }

    public int reevaluateProgram(long programId, Instant now) {
        int changed = 0;
        long lastId = 0;
        while (true) {
            long after = lastId;
            Batch batch = transactions.execute(tx -> reevaluateBatch(programId, now, after));
            changed += batch.changed();
            if (batch.size() < BATCH_SIZE) break;
            lastId = batch.lastId();
        }
        if (changed > 0) log.info("re-tiered {} member(s) for programId={}", changed, programId);
        return changed;
    }

    private record Batch(long lastId, int size, int changed) {}

    private Batch reevaluateBatch(long programId, Instant now, long after) {
        Boolean acquired = (Boolean) em
                .createNativeQuery("select pg_try_advisory_xact_lock(:pid)")
                .setParameter("pid", programId)
                .getSingleResult();
        if (Boolean.FALSE.equals(acquired)) {
            log.debug("programId={} tier reeval skipped — advisory lock held elsewhere", programId);
            return new Batch(after, 0, 0);
        }

        int changed = 0;
        var page = members.findActiveByProgramId(programId, after, Limit.of(BATCH_SIZE));
        for (Member m : page) {
            if (tierAuthority.recompute(m, now)) {
                changed++;   // managed entity; setCurrentTierCode dirties it for flush
            }
        }
        return new Batch(page.isEmpty() ? after : page.getLast().getMemberId(), page.size(), changed);
    }
}
