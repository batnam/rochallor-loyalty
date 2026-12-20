package io.github.batnam.loyalty.redemption.saga;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.redemption.config.RedemptionProperties;
import io.github.batnam.loyalty.redemption.elig.EligibilityDecision;
import io.github.batnam.loyalty.redemption.elig.EligibilityEngine;
import io.github.batnam.loyalty.redemption.elig.EligibilityEngine.MemberSnapshot;
import io.github.batnam.loyalty.redemption.error.RedemptionException;
import io.github.batnam.loyalty.redemption.event.RedemptionCompletedEvent;
import io.github.batnam.loyalty.redemption.event.RedemptionFailedEvent;
import io.github.batnam.loyalty.redemption.fulfil.AdapterRegistry;
import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import io.github.batnam.loyalty.redemption.fulfil.PartnerOutcome;
import io.github.batnam.loyalty.redemption.fulfil.RewardType;
import io.github.batnam.loyalty.redemption.fulfil.SagaContext;
import io.github.batnam.loyalty.redemption.ledger.LedgerClient;
import io.github.batnam.loyalty.redemption.ledger.LedgerDtos.MemberProjectionResponse;
import io.github.batnam.loyalty.redemption.ledger.LedgerDtos.ReservationResponse;
import io.github.batnam.loyalty.redemption.outbox.OutboxRelay;
import io.github.batnam.loyalty.redemption.reward.RewardView;
import io.github.batnam.loyalty.redemption.reward.Rewards;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.client.RestClientResponseException;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Redemption Orchestrator (L3 §3.2 / §3.3) — the two-phase Saga. {@link #submit} gates Eligibility,
 * reserves inventory + points, dispatches the {@code FulfillmentAdapter} for the Reward Type, then
 * commits (sync SUCCESS) / parks (async PENDING) / releases (FAILURE). {@link #resume} finishes a parked
 * saga from a partner outcome. The Saga is the only writer of {@code redemption_saga}; adapters only
 * return outcomes.
 *
 * <p>Cashback and vouchers persist the request and inventory hold before dispatch. Other adapters retain
 * their existing in-process transaction.
 */
@Service
public class RedemptionOrchestrator implements VoucherSettlement {

    private static final Logger log = LoggerFactory.getLogger(RedemptionOrchestrator.class);
    private static final ObjectMapper PARAMS = new ObjectMapper();
    private static final String AGGREGATE = "Redemption";

    private final TransactionOperations transactions;
    private final CashbackProcessor cashback;
    private final VoucherWorkflows workflows;
    private final Rewards rewards;
    private final EligibilityEngine eligibility;
    private final LedgerClient ledger;
    private final AdapterRegistry adapters;
    private final SagaRepository sagas;
    private final RedemptionIdempotencyRepository idempotency;
    private final OutboxRelay outbox;
    private final RedemptionProperties props;

    public RedemptionOrchestrator(Rewards rewards, EligibilityEngine eligibility,
                                  LedgerClient ledger, AdapterRegistry adapters, SagaRepository sagas,
                                  RedemptionIdempotencyRepository idempotency, OutboxRelay outbox,
                                  RedemptionProperties props, TransactionOperations transactions,
                                  CashbackProcessor cashback, VoucherWorkflows workflows) {
        this.workflows = workflows;
        this.transactions = transactions;
        this.cashback = cashback;
        this.rewards = rewards;
        this.eligibility = eligibility;
        this.ledger = ledger;
        this.adapters = adapters;
        this.sagas = sagas;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.props = props;
    }

    public RedemptionResult submit(long memberId, long customerId, String accountNumber, long programId,
                                   long rewardId, String idempotencyKey, String stepUpToken, boolean externalIdentity,
                                   Integer rewardRevision) {
        if (customerId < 0 && !externalIdentity) {
            throw RedemptionException.badRequest("INVALID_CIF", "v1 requires a bank CIF");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw RedemptionException.badRequest("INVALID_KEY", "expected an idempotency key of 1 to 128 characters");
        }
        var request = new Request(memberId, customerId, accountNumber, programId, rewardId, idempotencyKey, externalIdentity, rewardRevision);
        var replay = replay(request);
        if (replay.isPresent()) return replay.get();

        MemberProjectionResponse projection = ledger.projection(memberId, programId);
        Started started = transactions.execute(tx -> {
            idempotency.lockKey(idempotencyKey);
            return replay(request).map(r -> new Started(r, null)).orElseGet(() -> start(request, projection, stepUpToken));
        });
        RedemptionResult result = started.result();
        if (started.voucher() != null) {
            var response = adapters.resolve(RewardType.THIRD_PARTY_VOUCHER).fulfil(started.voucher());
            return transactions.execute(tx -> {
                var saga = sagas.findBySagaId(result.sagaId()).orElseThrow();
                if (saga.getStatus() == SagaStatus.FULFILLING) applyResult(saga, response);
                return RedemptionResult.of(saga, false);
            });
        }
        if (!result.replayed() && result.status() == SagaStatus.RESERVED) {
            return cashback.dispatch(result.sagaId(), accountNumber);
        }
        return result;
    }

    private record Request(long memberId, long customerId, String account, long programId, long rewardId, String key,
                           boolean externalIdentity, Integer rewardRevision) {}

    private Optional<RedemptionResult> replay(Request request) {
        return idempotency.findById(request.key()).map(key -> {
            RedemptionSaga original = sagas.findById(key.getSagaId()).orElseThrow();
            if (original.getMemberId() != request.memberId() || original.getProgramId() != request.programId()
                    || original.getRewardId() != request.rewardId()
                    || original.getCashback() != null && !cashback.matches(original.getCashback(),
                            request.customerId(), request.account())) {
                throw RedemptionException.conflict("IDEMPOTENCY_CONFLICT", "key belongs to another redemption");
            }
            if (original.getCashback() != null && original.getStatus() == SagaStatus.FAILED
                    && original.getReservationId() == null) {
                throw RedemptionException.conflict(original.getFailureReason(), "Core rejected the reservation");
            }
            return RedemptionResult.of(original, true);
        });
    }

    private record Started(RedemptionResult result, SagaContext voucher) {}

    private Started start(Request request, MemberProjectionResponse projection, String proof) {
        long memberId = request.memberId();
        long programId = request.programId();
        long rewardId = request.rewardId();
        String idempotencyKey = request.key();
        RewardView reward = rewards.find(rewardId)
                .filter(r -> r.programId() == programId)
                .orElseThrow(() -> RedemptionException.notFound("REWARD_NOT_FOUND", "reward " + rewardId));

        // A legacy request without a quote can only accept the initial catalogue price.
        int quoted = request.rewardRevision() == null ? 1 : request.rewardRevision();
        if (quoted != reward.revision()) {
            throw RedemptionException.conflict("QUOTE_CHANGED", "refresh the reward and confirm the current price");
        }
        if (!"ACTIVE".equals(projection.status())) {
            throw RedemptionException.conflict("MEMBER_INACTIVE", "active membership required for redemption");
        }
        if ("INELIGIBLE".equals(projection.eligibilityStatus())) {
            throw RedemptionException.conflict("TCS_REACCEPTANCE_REQUIRED", "current terms must be accepted");
        }
        MemberSnapshot member = new MemberSnapshot(projection.tierOrdinal(), null, null, projection.availablePoints(), projection.tenureDays());
        var gates = rewards.eligibilityRulesFor(rewardId);
        if (gates.perMemberCap() != null) sagas.lockMemberCap(memberId + ":" + rewardId);
        EligibilityDecision decision = eligibility.check(reward.active(), gates, member, reward.pointCost(),
                sagas.usedSlots(memberId, rewardId));
        if (!decision.eligible()) {
            throw RedemptionException.conflict(decision.reason().name(),
                    "redemption not eligible: " + decision.reason());
        }

        CashbackOrder order = null;
        if (RewardType.CASHBACK.name().equals(reward.rewardTypeCode())) {
            order = cashback.prepare(request.customerId(), request.account(), reward.revision(),
                    parseParams(reward.fulfillmentParams()), request.externalIdentity());
            cashback.authorize(order, request.account(), programId, rewardId, reward.revision(),
                    reward.pointCost(), idempotencyKey, proof);
        }

        // Inventory hold (atomic conditional decrement). Compensated on any later failure.
        if (!rewards.tryReserveInventory(rewardId)) {
            throw RedemptionException.conflict("INVENTORY_EXHAUSTED", "reward " + rewardId + " is out of stock");
        }

        if (order != null) {
            RedemptionSaga intent = sagas.save(RedemptionSaga.cashback(programId, memberId, rewardId,
                    reward.pointCost(), order));
            idempotency.save(RedemptionIdempotency.of(idempotencyKey, intent.getSagaId()));
            return new Started(RedemptionResult.of(intent, false), null);
        }

        // Phase 1 — reserve points in core. core is authoritative on balance (409 => restore inventory).
        ReservationResponse reservation;
        try {
            reservation = ledger.reserve(memberId, programId, reward.pointCost(), rewardId, idempotencyKey);
        } catch (RestClientResponseException e) {
            rewards.restoreInventory(rewardId);
            if (e.getStatusCode().value() == 409) {
                String code = e.getResponseBodyAs(CoreProblem.class).code();
                throw RedemptionException.conflict("BALANCE_INSUFFICIENT".equals(code)
                        ? "INSUFFICIENT_BALANCE" : code, "loyalty-core rejected the reservation");
            }
            throw e;
        }

        RedemptionSaga saga = sagas.save(RedemptionSaga.reserved(programId, memberId, rewardId,
                reward.rewardTypeCode(), reward.pointCost(), reservation.reservationId()));
        saga.beginFulfilling();

        // Phase 2 — dispatch the adapter and act on its outcome.
        SagaContext ctx = new SagaContext(saga.getSagaId(), null, programId, memberId, request.customerId(), request.account(),
                rewardId, reward.pointCost(), parseParams(reward.fulfillmentParams()));
        idempotency.save(RedemptionIdempotency.of(idempotencyKey, saga.getSagaId()));
        RewardType type = RewardType.valueOf(reward.rewardTypeCode());
        if (type == RewardType.THIRD_PARTY_VOUCHER) {
            // This reference and the request key must be visible before the first partner POST.
            saga.awaitResume("saga-" + saga.getSagaId());
            workflows.open(saga.getSagaId());
            return new Started(RedemptionResult.of(saga, false), ctx);
        }
        applyResult(saga, adapters.resolve(type).fulfil(ctx));
        return new Started(RedemptionResult.of(saga, false), null);
    }

    private void applyResult(RedemptionSaga saga, FulfilmentResult result) {
        switch (SagaDecider.onFulfilment(result, saga.getExternalRef())) {
            case SagaAction.Commit c -> {
                Long entryId = ledger.commit(saga.getReservationId(), c.outcomeRef(), result.qualifyingDelta());
                saga.commit(entryId, c.outcomeRef());
                emitCompleted(saga);
            }
            case SagaAction.Park p -> saga.awaitResume(p.externalRef());   // park; Resume Consumer finishes it
            case SagaAction.Release r -> {
                ledger.release(saga.getReservationId(), r.ledgerDetail());
                rewards.restoreInventory(saga.getRewardId());
                saga.fail(r.failureReason());
                emitFailed(saga, r.failureReason());
            }
        }
    }

    /**
     * Resume a parked (FULFILLING) saga from a partner outcome (L3 §3.3). Looked up by {@code externalRef};
     * a confirmed delivery after release must be reviewed without changing the financial result.
     */
    @Transactional
    public void resume(String externalRef, PartnerOutcome outcome) {
        Optional<RedemptionSaga> found = sagas.findByExternalRef(externalRef);
        if (found.isEmpty()) {
            log.debug("resume for unknown externalRef={} — ignoring", externalRef);
            return;
        }
        RedemptionSaga saga = found.get();
        if (saga.getStatus().isTerminal()) {
            if (outcome.success() && RewardType.THIRD_PARTY_VOUCHER.name().equals(saga.getRewardTypeCode())
                    && saga.recordLateDelivery()) {
                log.warn("Voucher delivered after release, review saga={}", saga.getSagaId());
            }
            return;
        }

        Optional<FulfilmentResult> resumed = adapters
                .resolve(RewardType.valueOf(saga.getRewardTypeCode()))
                .resume(externalRef, outcome);
        if (resumed.isEmpty()) {
            log.debug("adapter had nothing to resume for externalRef={}", externalRef);
            return;
        }

        FulfilmentResult result = resumed.get();
        if (workflows.record(saga.getSagaId(), result)) return;
        // Orders opened before the Engine deployment retain their original settlement path.
        applyResult(saga, result);
        sagas.save(saga);
    }

    @Override
    @Transactional
    public void settleVoucher(UUID reference, String instanceId, boolean commit) {
        var evidence = workflows.verify(reference, instanceId, commit);
        var saga = sagas.findBySagaId(evidence.sagaId()).orElseThrow();
        if (saga.getStatus().isTerminal()) {
            if (commit) saga.recordLateDelivery();
            return;
        }
        if (saga.getStatus() != SagaStatus.FULFILLING
                || !RewardType.THIRD_PARTY_VOUCHER.name().equals(saga.getRewardTypeCode())) {
            throw new IllegalStateException("Unexpected voucher state");
        }
        applyResult(saga, commit ? FulfilmentResult.success(evidence.code())
                : FulfilmentResult.failure("partner reported provisioning failure"));
    }

    /** Core already returned the points. Serialise with webhook handling before returning stock. */
    @Transactional
    public void reservationReleased(long reservationId) {
        sagas.findByReservationId(reservationId).ifPresent(saga -> {
            if (saga.getStatus() != SagaStatus.FULFILLING) return;
            saga.release("RESERVATION_TTL_EXPIRED");
            if (workflows.expire(saga.getSagaId())) saga.recordLateDelivery();
            rewards.restoreInventory(saga.getRewardId());
            emitFailed(saga, saga.getFailureReason());
        });
    }

    private record CoreProblem(String code) {}

    private void emitCompleted(RedemptionSaga saga) {
        outbox.enqueue(AGGREGATE, "RedemptionCompleted", props.topics().redemptionCompleted(),
                String.valueOf(saga.getMemberId()), RedemptionCompletedEvent.from(saga));
    }

    private void emitFailed(RedemptionSaga saga, String reason) {
        outbox.enqueue(AGGREGATE, "RedemptionFailed", props.topics().redemptionFailed(),
                String.valueOf(saga.getMemberId()), RedemptionFailedEvent.from(saga, reason));
    }

    private static Map<String, Object> parseParams(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return PARAMS.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("corrupt fulfillment_params JSON", e);
        }
    }
}
