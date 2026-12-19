package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.api.dto.EarnRequest;
import io.github.batnam.loyalty.core.api.dto.LedgerEntryResponse;
import io.github.batnam.loyalty.core.ledger.AppendResult;
import io.github.batnam.loyalty.core.ledger.LedgerService;
import io.github.batnam.loyalty.core.reversal.PaymentStore;
import io.github.batnam.loyalty.core.error.CoreException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Ledger API (loyalty-core.yaml, tag Ledger). Internal-only — called by {@code loyalty-earning} on
 * every matching rule fire. {@code 201} on a fresh write, {@code 200} on an idempotent replay.
 */
@RestController
@RequestMapping("/ledger")
public class LedgerController {

    private final LedgerService ledger;

    private final PaymentStore payments;

    public LedgerController(LedgerService ledger, PaymentStore payments) {
        this.payments = payments;
        this.ledger = ledger;
    }

    @Transactional
    @PostMapping("/earn")
    public ResponseEntity<LedgerEntryResponse> earn(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody EarnRequest req) {
        int separator = req.sourceRef().lastIndexOf(':');
        if (separator > 0) {
            String event = req.sourceRef().substring(0, separator);
            payments.lock(event);
            if (payments.unallocated(event) || !payments.payments(event).isEmpty()
                    && !payments.replayOfKnownGrant(event, req.sourceRef(), req.programId(), req.memberId(),
                    req.qualifyingDelta() == null ? 0 : req.qualifyingDelta(),
                    req.redeemableDelta() == null ? 0 : req.redeemableDelta())) {
                throw CoreException.conflict("EARN_CONFLICT", "payment has an immutable earn decision");
            }
        }
        AppendResult result = ledger.appendEarn(
                req.memberId(), req.programId(), req.sourceRef(),
                req.qualifyingDelta() != null ? req.qualifyingDelta() : 0,
                req.redeemableDelta() != null ? req.redeemableDelta() : 0,
                req.earnSourceCode(), req.currency(), req.occurredAt());
        HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(LedgerEntryResponse.from(result.entry()));
    }
}
