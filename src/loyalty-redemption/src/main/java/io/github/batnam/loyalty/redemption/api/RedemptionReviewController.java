package io.github.batnam.loyalty.redemption.api;

import io.github.batnam.loyalty.redemption.error.RedemptionException;
import io.github.batnam.loyalty.redemption.fulfil.RewardType;
import io.github.batnam.loyalty.redemption.fulfil.VoucherProvider;
import io.github.batnam.loyalty.redemption.saga.RedemptionOrchestrator;
import io.github.batnam.loyalty.redemption.saga.SagaStatus;
import io.github.batnam.loyalty.redemption.saga.CashbackOrder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import io.github.batnam.loyalty.redemption.saga.RedemptionSaga;
import io.github.batnam.loyalty.redemption.saga.SagaRepository;
import org.springframework.data.domain.Limit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/** Internal work queue for Payments Operations. */
@RestController
public class RedemptionReviewController {
    private final SagaRepository sagas;

    private final VoucherProvider provider;
    private final RedemptionOrchestrator orchestrator;

    public RedemptionReviewController(SagaRepository sagas, VoucherProvider provider, RedemptionOrchestrator orchestrator) {
        this.sagas = sagas;
        this.provider = provider;
        this.orchestrator = orchestrator;
    }

    @PostMapping("/reconciliation/vouchers/{id}/lookup")
    public LookupResult lookup(@PathVariable long id) {
        var saga = sagas.findById(id).filter(s -> RewardType.THIRD_PARTY_VOUCHER.name().equals(s.getRewardTypeCode()))
                .orElseThrow(() -> RedemptionException.notFound("VOUCHER_NOT_FOUND", "unknown voucher redemption"));
        if (!provider.supportsLookup()) {
            throw RedemptionException.conflict("LOOKUP_DISABLED", "partner does not support status lookup");
        }
        if (saga.getStatus() != SagaStatus.COMMITTED && saga.getExternalRef() != null) {
            String ref = saga.getExternalRef();
            provider.lookup(ref).ifPresent(outcome -> orchestrator.resume(ref, outcome));
        }
        return new LookupResult(id, sagas.findById(id).orElseThrow().getStatus());
    }

    public record LookupResult(long redemptionId, SagaStatus status) {}

    @GetMapping("/reconciliation/vouchers")
    public List<LateVoucher> vouchers(@RequestParam(defaultValue = "0") long after) {
        return sagas.findByLateDeliveryAtNotNullAndSagaIdGreaterThanOrderBySagaId(after, Limit.of(100)).stream()
                .map(s -> new LateVoucher(s.getSagaId(), s.getReservationId(), s.getLateDeliveryAt())).toList();
    }

    public record LateVoucher(long redemptionId, long reservationId, Instant lateDeliveryAt) {}

    @GetMapping("/reconciliation/cashback")
    public List<Case> outstanding(@RequestParam(defaultValue = "0") long after) {
        return sagas.unresolvedCashback(after, Limit.of(100)).stream().map(Case::of).toList();
    }

    public record Case(long redemptionId, String orderId, Long reservationId, Instant createdAt,
                       String status, CashbackOrder.Decision decision, int attempts, Instant nextCheck, boolean manualReview) {
        static Case of(RedemptionSaga saga) {
            var order = saga.getCashback();
            return new Case(saga.getSagaId(), order.id(), saga.getReservationId(), saga.getCreatedAt(),
                    saga.getStatus().name(), order.decision(), order.checkCount(), order.nextCheck(),
                    order.nextCheck() == null);
        }
    }
}
