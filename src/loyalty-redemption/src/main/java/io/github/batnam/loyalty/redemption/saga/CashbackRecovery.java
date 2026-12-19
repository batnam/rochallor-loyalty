package io.github.batnam.loyalty.redemption.saga;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Duration;
import java.time.Instant;

/** Retry lookup or idempotent Core settlement, never disbursement. */
@Component
public class CashbackRecovery {
    private static final Logger log = LoggerFactory.getLogger(CashbackRecovery.class);
    private final SagaRepository sagas;
    private final TransactionOperations tx;
    private final CashbackProcessor processor;
    private final Duration delay;
    private final int maxChecks;
    private final String owner;

    public CashbackRecovery(SagaRepository sagas, TransactionOperations tx, CashbackProcessor processor,
                            @Value("${redemption.cashback.retry-delay:PT30S}") Duration delay,
                            @Value("${redemption.cashback.max-checks:10}") int maxChecks,
                            @Value("${redemption.cashback.owner:payments-ops}") String owner) {
        this.owner = owner;
        this.sagas = sagas;
        this.tx = tx;
        this.processor = processor;
        this.delay = delay;
        this.maxChecks = maxChecks;
    }

    @Scheduled(fixedDelayString = "${redemption.cashback.poll:PT5S}")
    @SchedulerLock(name = "cashbackRecovery", lockAtMostFor = "PT5M")
    public void reconcile() {
        for (long id : sagas.dueCashback(Instant.now(), Limit.of(20))) {
            try {
                RedemptionSaga saga = tx.execute(ignored -> claim(id));
                if (saga != null) processor.retry(saga);
            } catch (RuntimeException e) {
                log.warn("Cashback recovery saga={} cause={}", id, e.getClass().getSimpleName());
            }
        }
    }

    private RedemptionSaga claim(long id) {
        RedemptionSaga saga = sagas.findBySagaId(id).orElseThrow();
        CashbackOrder order = saga.getCashback();
        Instant now = Instant.now();
        if (saga.getStatus().isTerminal() || order.nextCheck() == null || order.nextCheck().isAfter(now)) return null;
        if (order.checkCount() >= maxChecks) {
            order.stopChecks();
            log.error("Cashback requires manual review owner={} saga={} order={} since={}",
                    owner, id, order.id(), saga.getCreatedAt());
            return null;
        }
        order.startCheck(now.plus(delay));
        log.info("Checking cashback saga={} attempt={} status={}", id, order.checkCount(), saga.getStatus());
        return saga;
    }
}
