package io.github.batnam.loyalty.redemption.saga;

import io.github.batnam.loyalty.redemption.config.RedemptionProperties;
import io.github.batnam.loyalty.redemption.error.RedemptionException;
import io.github.batnam.loyalty.redemption.event.RedemptionCompletedEvent;
import io.github.batnam.loyalty.redemption.event.RedemptionFailedEvent;
import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import io.github.batnam.loyalty.redemption.fulfil.SagaContext;
import io.github.batnam.loyalty.redemption.fulfil.adapter.CashbackAdapter;
import io.github.batnam.loyalty.redemption.ledger.LedgerClient;
import io.github.batnam.loyalty.redemption.ledger.LedgerDtos.ReservationResponse;
import io.github.batnam.loyalty.redemption.outbox.OutboxRelay;
import io.github.batnam.loyalty.redemption.reward.Rewards;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** No HTTP call runs under the saga lock. Only the creator may send a bank instruction. */
@Service
public class CashbackProcessor {
    private static final Logger log = LoggerFactory.getLogger(CashbackProcessor.class);
    private final TransactionOperations tx;
    private final SagaRepository sagas;
    private final LedgerClient ledger;
    private final Rewards rewards;
    private final CashbackAdapter adapter;
    private final OutboxRelay outbox;
    private final RedemptionProperties.Topics topics;
    private final String accountKey;
    private final StepUpVerifier stepUp;
    private final Duration retryDelay;
    private final Set<String> currencies;

    public CashbackProcessor(TransactionOperations tx, SagaRepository sagas, LedgerClient ledger, Rewards rewards,
                             CashbackAdapter adapter, OutboxRelay outbox, RedemptionProperties props, StepUpVerifier stepUp,
                             @Value("${redemption.cashback.account-key:}") String accountKey,
                             @Value("${redemption.cashback.retry-delay:PT30S}") Duration retryDelay,
                             @Value("${bank.allowed-currencies:VND,USD,THB}") Set<String> currencies) {
        this.stepUp = stepUp;
        this.currencies = currencies;
        this.retryDelay = retryDelay;
        this.tx = tx;
        this.sagas = sagas;
        this.ledger = ledger;
        this.rewards = rewards;
        this.adapter = adapter;
        this.outbox = outbox;
        this.topics = props.topics();
        this.accountKey = accountKey;
    }

    CashbackOrder prepare(long customer, String account, int revision, Map<String, Object> params,
                          boolean externalIdentity) {
        if (account == null || account.isBlank()) {
            throw RedemptionException.badRequest("ACCOUNT_REQUIRED", "cashback requires a target account");
        }
        boolean minor = params.containsKey("amountMinor");
        if (minor && params.containsKey("amount")) {
            throw RedemptionException.badRequest("INVALID_PAYOUT", "specify a single payout unit");
        }
        Object amount = params.get(minor ? "amountMinor" : "amount");
        Object currency = minor || externalIdentity ? params.get("currency") : params.getOrDefault("currency", "VND");
        if (!(amount instanceof Integer || amount instanceof Long) || ((Number) amount).longValue() <= 0
                || !(currency instanceof String code) || !currencies.contains(code)
                || !minor && ("THB".equals(code) || externalIdentity && !"VND".equals(code))) {
            throw RedemptionException.badRequest("INVALID_PAYOUT", "expected positive integer amount and currency");
        }
        return new CashbackOrder(customer, tag(customer, account), revision, ((Number) amount).longValue(),
                code, minor || externalIdentity, Instant.now().plus(retryDelay));
    }

    void authorize(CashbackOrder order, String account, long program, long reward, int revision,
                   long points, String key, String proof) {
        stepUp.verify(order, account, program, reward, revision, points, key, proof);
    }

    boolean matches(CashbackOrder order, long customer, String account) {
        return account != null && order.matches(customer, tag(customer, account));
    }

    private String tag(long customer, String account) {
        if (accountKey.isBlank()) {
            throw RedemptionException.conflict("CASHBACK_DISABLED", "cashback account key is missing");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(accountKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((customer + ":" + account).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot protect account reference", e);
        }
    }

    RedemptionResult dispatch(long id, String account) {
        RedemptionSaga saga = sagas.findById(id).orElseThrow();
        try {
            protect(saga, account);
        } catch (RestClientException e) {
            log.warn("Core outcome pending for saga={} cause={}", id, e.getClass().getSimpleName());
        }
        return RedemptionResult.of(sagas.findById(id).orElseThrow(), false);
    }

    private void protect(RedemptionSaga saga, String account) {
        long id = saga.getSagaId();
        CashbackOrder order = saga.getCashback();
        ReservationResponse hold;
        try {
            hold = account == null ? recoverHold(saga) : ledger.reserveCashback(saga.getMemberId(), order.customerId(), saga.getProgramId(),
                    saga.getPointCost(), saga.getRewardId(), order.id());
        } catch (RestClientResponseException e) {
            if (account == null || e.getStatusCode().value() != 409) throw e;
            var problem = e.getResponseBodyAs(CoreProblem.class);
            String code = problem == null || problem.code() == null ? "RESERVATION_REJECTED" : problem.code();
            // Recovery owns cancellation, even if this delayed request sees the fence first.
            if ("CASHBACK_FENCED".equals(code)) return;
            if ("BALANCE_INSUFFICIENT".equals(code)) code = "INSUFFICIENT_BALANCE";
            String reason = code;
            tx.executeWithoutResult(ignored -> {
                RedemptionSaga current = locked(id);
                if (current.getStatus() == SagaStatus.RESERVED) fail(current, reason);
            });
            throw RedemptionException.conflict(code, "Core rejected the reservation");
        }
        if (hold == null || !"RECONCILING".equals(hold.status()) || hold.reservationId() == null
                || !saga.getMemberId().equals(hold.memberId()) || !saga.getProgramId().equals(hold.programId())
                || hold.points() != saga.getPointCost()) return;

        var submission = account == null ? null : prepareSubmission(saga, account);
        // Once this commits, even a crash before the HTTP response permits only lookup by order ID.
        boolean claimed = tx.execute(ignored -> {
            RedemptionSaga current = locked(id);
            if (current.getStatus() != SagaStatus.RESERVED) return false;
            current.protect(hold.reservationId());
            // No bank call is possible if the creator died or pre-flight lookup failed.
            if (submission == null) current.getCashback().recordDecision(CashbackOrder.Decision.CANCELLED, null);
            return true;
        });
        if (!claimed) return;
        if (submission == null) {
            settle(sagas.findById(id).orElseThrow());
            return;
        }
        decide(id, submission.get());
    }

    private ReservationResponse recoverHold(RedemptionSaga saga) {
        String order = saga.getCashback().id();
        var receipt = ledger.fenceCashback(order);
        if (receipt == null || !order.equals(receipt.orderId())) return null;
        if ("EXISTS".equals(receipt.status())) return receipt.reservation();
        if ("FENCED".equals(receipt.status()) && receipt.reservation() == null) {
            tx.executeWithoutResult(ignored -> {
                RedemptionSaga current = locked(saga.getSagaId());
                if (current.getStatus() != SagaStatus.RESERVED || current.getReservationId() != null
                        || current.getCashback().decision() != null) return;
                current.getCashback().recordDecision(CashbackOrder.Decision.CANCELLED, null);
                fail(current, "CANCELLED_BEFORE_PAYOUT");
            });
        }
        return null;
    }

    private Supplier<FulfilmentResult> prepareSubmission(RedemptionSaga saga, String account) {
        CashbackOrder order = saga.getCashback();
        var ctx = new SagaContext(saga.getSagaId(), order.id(), saga.getProgramId(), saga.getMemberId(), order.customerId(),
                account, saga.getRewardId(), saga.getPointCost(),
                Map.of(order.inMinorUnits() ? "amountMinor" : "amount", order.amount(), "currency", order.currency()));
        try {
            return adapter.prepare(ctx);
        } catch (RestClientException unavailable) {
            log.warn("Cancelled before payout, identity unavailable for saga={}", saga.getSagaId());
            return null;
        }
    }

    void retry(RedemptionSaga saga) {
        if (saga.getStatus() == SagaStatus.RESERVED) {
            protect(saga, null);
        } else if (saga.getCashback().decision() == null) {
            decide(saga.getSagaId(), adapter.lookup(saga.getCashback().id()));
        } else {
            settle(saga);
        }
    }

    private void decide(long id, FulfilmentResult result) {
        if (result.isPending()) return;
        RedemptionSaga saga = tx.execute(ignored -> {
            RedemptionSaga current = locked(id);
            if (current.getStatus() != SagaStatus.RECONCILING || current.getCashback().decision() != null) return null;
            current.getCashback().recordDecision(result.isSuccess() ? CashbackOrder.Decision.PAID
                    : CashbackOrder.Decision.DECLINED, result.externalRef());
            return current;
        });
        if (saga != null) settle(saga);
    }

    private void settle(RedemptionSaga saga) {
        CashbackOrder order = saga.getCashback();
        ReservationResponse response = ledger.settleCashback(saga.getReservationId(), order);
        boolean paid = order.decision() == CashbackOrder.Decision.PAID;
        if (response == null || !saga.getReservationId().equals(response.reservationId())
                || !(paid ? "COMMITTED" : "RELEASED").equals(response.status())
                || paid && response.ledgerEntryId() == null) return;

        tx.executeWithoutResult(ignored -> {
            RedemptionSaga current = locked(saga.getSagaId());
            if (current.getStatus() != SagaStatus.RECONCILING) return;
            if (paid) {
                current.commit(response.ledgerEntryId(), order.paymentRef());
                current.getCashback().stopChecks();
                outbox.enqueue("Redemption", "RedemptionCompleted", topics.redemptionCompleted(),
                        current.getMemberId().toString(), RedemptionCompletedEvent.from(current));
            } else {
                fail(current, order.decision() == CashbackOrder.Decision.CANCELLED
                        ? "CANCELLED_BEFORE_PAYOUT" : "CASHBACK_DECLINED");
            }
        });
    }

    private void fail(RedemptionSaga saga, String reason) {
        saga.fail(reason);
        saga.getCashback().stopChecks();
        rewards.restoreInventory(saga.getRewardId());
        outbox.enqueue("Redemption", "RedemptionFailed", topics.redemptionFailed(),
                saga.getMemberId().toString(), RedemptionFailedEvent.from(saga,
                        saga.getReservationId() == null ? "ELIGIBILITY_REJECTED" : "PARTNER_FAILURE"));
    }

    private RedemptionSaga locked(long id) {
        return sagas.findBySagaId(id).orElseThrow();
    }

    private record CoreProblem(String code) {}
}
