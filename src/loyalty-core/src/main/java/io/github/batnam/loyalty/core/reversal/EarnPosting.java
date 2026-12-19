package io.github.batnam.loyalty.core.reversal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.core.api.dto.EarnEventRequest;
import io.github.batnam.loyalty.core.domain.ledger.LedgerEntryView;
import io.github.batnam.loyalty.core.domain.refund.PaymentAmount;
import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.ledger.LedgerService;
import io.github.batnam.loyalty.core.member.MemberRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** The receipt, all granted entries and any waiting refunds form one Core transaction. */
@Service
public class EarnPosting {
    private final PaymentStore store;
    private final LedgerService ledger;
    private final MemberRepository members;
    private final ReversalService reversals;
    private final ObjectMapper mapper;

    public EarnPosting(PaymentStore store, LedgerService ledger, MemberRepository members,
                       ReversalService reversals, ObjectMapper mapper) {
        this.store = store;
        this.ledger = ledger;
        this.members = members;
        this.reversals = reversals;
        this.mapper = mapper;
    }

    @Transactional
    public void noTargets(PaymentStore.Unallocated event) {
        if (event.eventId() == null || event.eventId().isBlank() || event.occurredAt() == null
                || event.earnSourceCode() == null) {
            throw CoreException.badRequest("INVALID_EVENT", "missing event, time or source");
        }
        store.lock(event.eventId());
        if (!store.payments(event.eventId()).isEmpty() || store.hasRecordedEarn(event.eventId())) throw conflict();
        Long amount = PaymentAmount.minor(event.amount(), event.currency());
        if (event.amount() != null && amount == null) {
            throw CoreException.badRequest("INVALID_AMOUNT", "amount requires exact minor units and currency");
        }
        try {
            store.recordUnallocated(event, mapper.writeValueAsString(event), amount);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot persist no-target decision", e);
        } catch (IllegalArgumentException e) {
            throw conflict();
        }
        reversals.applyWaiting(event.eventId());
    }

    @Transactional
    public void closeEnrollment(String eventId, List<Long> excluded) {
        if (eventId == null || excluded == null || excluded.isEmpty()) throw conflict();
        store.lock(eventId);
        if (!store.missingTargets(eventId).equals(excluded)) throw conflict();
        for (long program : excluded) store.exclude(eventId, program);
        var payment = store.payments(eventId).getFirst();
        for (var refund : store.waiting(eventId)) store.finish(refund, payment);
    }

    @Transactional
    public List<LedgerEntryView> post(EarnEventRequest request) {
        validate(request);
        String eventId = request.eventId();
        store.lock(eventId);
        var member = members.findByIdForUpdate(request.memberId())
                .orElseThrow(() -> CoreException.notFound("MEMBER_NOT_FOUND", "unknown membership"));
        if (member.getCustomerId() != request.customerId() || member.getProgramId() != request.programId()) {
            throw CoreException.conflict("CUSTOMER_MISMATCH", "membership does not match the event");
        }
        String snapshot;
        try {
            snapshot = mapper.writeValueAsString(request);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot persist earn snapshot", e);
        }
        if (store.unallocated(eventId) || store.excluded(eventId, request.programId())) throw conflict();
        var receipts = store.payments(eventId);
        var existing = receipts.stream().filter(p -> p.programId() == request.programId()).findFirst();
        boolean replay = existing.isPresent() && store.matches(eventId, request.programId(), snapshot);
        var priorRefs = new HashSet<String>();
        if (existing.isPresent()) {
            if (!replay && !store.extend(eventId, request.programId(), snapshot)) throw conflict();
            for (var grant : store.grants(existing.get())) priorRefs.add(grant.sourceRef());
        } else {
            // A previous writer may have stopped between rules. A new evaluation is not evidence
            // of the complete original grant set, even when the new list is empty or disjoint.
            if (receipts.isEmpty() ? store.hasRecordedEarn(eventId)
                    : request.targetPrograms() == null || !store.sameSource(eventId, snapshot)) throw conflict();
            Long amountMinor = PaymentAmount.minor(request.amount(), request.currency());
            if (request.amount() != null && amountMinor == null) {
                throw CoreException.badRequest("INVALID_AMOUNT", "amount requires exact minor units and currency");
            }
            try {
                long points = request.grants().stream().mapToLong(EarnEventRequest.Grant::redeemableDelta)
                        .reduce(0L, Math::addExact);
                long qualifying = request.grants().stream().mapToLong(EarnEventRequest.Grant::qualifyingDelta)
                        .reduce(0L, Math::addExact);
                Math.addExact(member.getRedeemableBalance(), points);
                Math.addExact(member.getQualifyingBalance(), qualifying);
            } catch (ArithmeticException overflow) {
                throw CoreException.badRequest("BALANCE_OVERFLOW", "grant or balance exceeds supported range");
            }
            store.insert(new PaymentStore.Payment(eventId, request.customerId(), request.memberId(),
                    request.programId(), request.currency(), amountMinor,
                    0, false), snapshot);
        }
        String tier = request.targetPrograms() == null ? null : members.tierAt(request.memberId(), request.occurredAt());
        var entries = new ArrayList<LedgerEntryView>();
        for (var grant : request.grants()) {
            var result = ledger.appendEarn(request.memberId(), request.programId(), grant.sourceRef(),
                    grant.qualifyingDelta(), grant.redeemableDelta(), request.earnSourceCode(),
                    request.currency(), request.occurredAt(), tier, grant.expiryMonths());
            // A legacy grant cannot be silently adopted by a different payment.
            if (result.replayed() != priorRefs.contains(grant.sourceRef())) throw conflict();
            if (!result.replayed()) {
                var recovery = grant.recovery();
                store.linkGrant(eventId, request.programId(), result.entry().entryId(), grant.proportional(),
                        recovery != null && recovery.floorQualifying(), recovery != null && recovery.floorRedeemable(),
                        recovery != null && recovery.restoreCap());
            }
            entries.add(result.entry());
        }
        if (!replay) {
            existing.ifPresent(payment -> reversals.reconcileAdded(payment, priorRefs));
            reversals.applyWaiting(eventId);
        }
        return entries;
    }

    private static CoreException conflict() {
        return CoreException.conflict("EARN_CONFLICT", "event or grant already belongs to a different evaluation");
    }

    private static void validate(EarnEventRequest request) {
        if (request.eventId() == null || request.eventId().isBlank() || request.occurredAt() == null
                || request.grants() == null || request.earnSourceCode() == null) {
            throw CoreException.badRequest("INVALID_EVENT", "missing event, time, source or grants");
        }
        if (Boolean.TRUE.equals(request.partial()) && (request.grants().isEmpty()
                || request.grants().stream().anyMatch(g -> g == null || g.recovery() == null)))
            throw CoreException.badRequest("INVALID_PARTIAL", "partial receipts require policy grants");
        HashSet<String> seen = new HashSet<>();
        String prefix = request.eventId() + ":";
        var targets = request.targetPrograms();
        if (targets != null) {
            if (!targets.contains(request.programId()) || targets.stream().anyMatch(id -> id == null || id <= 0)
                    || !targets.equals(targets.stream().distinct().sorted().toList())) {
                throw CoreException.badRequest("INVALID_TARGETS", "expected sorted, distinct target programs");
            }
            prefix += request.programId() + "." + request.memberId() + ".";
        }
        for (var grant : request.grants()) {
            if (grant == null || grant.sourceRef() == null || !grant.sourceRef().startsWith(prefix)
                    || !grant.sourceRef().substring(prefix.length()).matches(
                            grant.recovery() == null ? "[0-9]+" : "[0-9]+([.][0-9]{1,2})?")
                    || grant.sourceRef().length() > 320 || !seen.add(grant.sourceRef())
                    || grant.expiryMonths() != null && (grant.expiryMonths() < 1 || grant.expiryMonths() > 1200)
                    || grant.qualifyingDelta() < 0 || grant.redeemableDelta() < 0) {
                throw CoreException.badRequest("INVALID_GRANT", "invalid grant or duplicate rule");
            }
        }
    }
}
