package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.api.dto.EarnEventRequest;
import io.github.batnam.loyalty.core.api.dto.LedgerEntryResponse;
import io.github.batnam.loyalty.core.reversal.EarnPosting;
import io.github.batnam.loyalty.core.reversal.PaymentStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class PaymentController {
    private final EarnPosting posting;
    private final PaymentStore store;

    public PaymentController(EarnPosting posting, PaymentStore store) {
        this.posting = posting;
        this.store = store;
    }

    @PostMapping("/ledger/earn-events")
    public List<LedgerEntryResponse> post(@RequestBody EarnEventRequest request) {
        return posting.post(request).stream().map(LedgerEntryResponse::from).toList();
    }

    @PostMapping("/ledger/earn-events/no-targets")
    public void noTargets(@RequestBody PaymentStore.Unallocated event) {
        posting.noTargets(event);
    }

    public record EnrollmentClosure(String eventId, List<Long> excluded) {}

    @PostMapping("/ledger/earn-events/close-enrollment")
    public void closeEnrollment(@RequestBody EnrollmentClosure closure) {
        posting.closeEnrollment(closure.eventId(), closure.excluded());
    }

    @GetMapping("/reconciliation/recovery-shortfalls")
    public List<PaymentStore.Shortfall> shortfalls(@RequestParam long programId,
                                                   @RequestParam(defaultValue = "0") long after) {
        return store.shortfalls(programId, after);
    }

    @GetMapping("/reconciliation/refunds")
    public List<PaymentStore.Refund> cases(@RequestParam(defaultValue = "0") long after) {
        return store.cases(after);
    }
}
