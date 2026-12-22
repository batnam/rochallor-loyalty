package io.github.batnam.loyalty.core.reversal;

import io.github.batnam.loyalty.core.domain.ledger.LedgerEntryView;
import io.github.batnam.loyalty.core.domain.port.Ledger;
import io.github.batnam.loyalty.core.domain.refund.PaymentAmount;
import io.github.batnam.loyalty.core.ledger.LedgerService;
import io.github.batnam.loyalty.core.member.Member;
import io.github.batnam.loyalty.core.member.MemberRepository;
import io.github.batnam.loyalty.core.reservation.ReservationRepository;
import io.github.batnam.loyalty.core.outbox.OutboxRelay;
import io.github.batnam.loyalty.core.reversal.PaymentStore.Grant;
import io.github.batnam.loyalty.core.reversal.PaymentStore.Payment;
import io.github.batnam.loyalty.core.reversal.PaymentStore.Refund;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Serialise by original event. Each refund claims its own ID and only the cumulative rounding delta. */
@Service
public class ReversalService {
    private final Ledger ledgerPort;
    private final LedgerService ledger;
    private final OutboxRelay outbox;
    private final PaymentStore store;
    private final MemberRepository members;
    private final ReservationRepository reservations;

    public ReversalService(Ledger ledgerPort, LedgerService ledger, OutboxRelay outbox, PaymentStore store,
                           MemberRepository members, ReservationRepository reservations) {
        this.reservations = reservations;
        this.ledgerPort = ledgerPort;
        this.ledger = ledger;
        this.outbox = outbox;
        this.store = store;
        this.members = members;
    }

    @Transactional
    public void reversePaymentEvent(String original, String reversal, long customer, BigDecimal amount, String currency) {
        store.lock(original);
        if (!store.register(reversal, original, customer, amount, currency)) return;
        applyWaiting(original);
    }

    /** Caller holds the same transaction-scoped lock for either order of arrival. */
    void applyWaiting(String eventId) {
        for (Refund refund : store.waiting(eventId)) {
            if (refund.amount() != null && PaymentAmount.minor(refund.amount(), refund.currency()) == null) {
                store.resolve(refund, "REJECTED", "INVALID_AMOUNT_OR_CURRENCY");
                continue;
            }
            var payments = store.payments(eventId);
            if (payments.isEmpty() && !store.resolveUnallocated(refund)) legacyOrWaiting(refund);
            for (var payment : payments) {
                if (!store.resolved(refund, payment)) apply(refund, payment);
            }
        }
    }

    private void apply(Refund refund, Payment payment) {
        if (payment.customerId() != refund.customerId()) {
            store.resolveTarget(refund, payment, "REJECTED", "CUSTOMER_MISMATCH");
            return;
        }
        if (refund.currency() != null && !refund.currency().equals(payment.currency())) {
            store.resolveTarget(refund, payment, "REJECTED", "CURRENCY_MISMATCH");
            return;
        }
        if (payment.amount() == null && refund.amount() != null) {
            store.resolveTarget(refund, payment, "REVIEW", "MISSING_ORIGINAL_AMOUNT");
            return;
        }
        long original = payment.amount() == null ? 0 : payment.amount();
        long increment = refund.amount() == null ? original - payment.refunded()
                : PaymentAmount.minor(refund.amount(), refund.currency());
        if (payment.fullyReversed() || increment > original - payment.refunded()) {
            store.resolveTarget(refund, payment, "REJECTED", "EXCEEDS_ORIGINAL");
            return;
        }
        long total = payment.refunded() + increment;
        boolean full = total == original;
        Member member = members.findByIdForUpdate(payment.memberId()).orElseThrow();
        List<Grant> grants = store.grants(payment);
        if (!full && grants.stream().anyMatch(g -> !g.proportional())) {
            store.resolveTarget(refund, payment, "REVIEW", "NON_PROPORTIONAL_REWARD");
            return;
        }
        if (grants.stream().anyMatch(Grant::corrected)) {
            store.resolveTarget(refund, payment, "REVIEW", "CLOSURE_ADJUSTMENT");
            return;
        }
        if (grants.stream().anyMatch(g -> g.expired() > 0)) {
            store.resolveTarget(refund, payment, "REVIEW", "EXPIRED_POINTS");
            return;
        }

        boolean shortfall = recover(refund, payment, member, grants, payment.refunded(), total, original);
        store.advance(payment, total, full);
        store.resolveTarget(refund, payment, shortfall ? "REVIEW" : "APPLIED",
                shortfall ? "RECOVERY_SHORTFALL" : grants.isEmpty() ? "NO_POINTS" : null);
    }

    /** Newly posted grants inherit the cumulative refund while earlier grants stay untouched. */
    void reconcileAdded(Payment payment, java.util.Set<String> existing) {
        if (payment.refunded() == 0 && !payment.fullyReversed()) return;
        Member member = members.findByIdForUpdate(payment.memberId()).orElseThrow();
        var grants = store.grants(payment).stream().filter(g -> !existing.contains(g.sourceRef())).toList();
        if (grants.isEmpty()) return;
        if (!payment.fullyReversed() && grants.stream().anyMatch(g -> !g.proportional()))
            throw io.github.batnam.loyalty.core.error.CoreException.conflict("REVIEW_REQUIRED",
                    "non-proportional supplement after partial refund");
        var refund = store.lastAppliedRefund(payment);
        recover(refund, payment, member, grants, 0, payment.refunded(), payment.amount() == null ? 0 : payment.amount());
    }

    private boolean recover(Refund refund, Payment payment, Member member, List<Grant> grants,
                            long previous, long total, long original) {
        long availableQ = Math.max(0, member.getQualifyingBalance());
        long availableR = Math.max(0, Math.max(0, member.getRedeemableBalance())
                - reservations.unavailablePoints(payment.memberId(), Instant.now()));
        boolean shortfall = false;
        List<LedgerEntryView> debits = new ArrayList<>();
        for (Grant grant : grants) {
            long q = delta(grant.qualifying(), previous, total, original);
            long r = delta(grant.redeemable(), previous, total, original);
            long dueQ = q, dueR = r;
            if (grant.floorQualifying()) q = Math.min(q, availableQ);
            if (grant.floorRedeemable()) r = Math.min(r, availableR);
            availableQ = Math.max(0, availableQ - q);
            availableR = Math.max(0, availableR - r);
            if (q < dueQ || r < dueR) {
                shortfall = true;
                store.shortfall(refund.id(), grant.entryId(), dueQ - q, dueR - r);
            }
            if (q == 0 && r == 0) continue;
            String ref = "refund/" + refund.id() + "/" + grant.entryId();
            var result = ledger.appendReversed(payment.memberId(), payment.programId(), q, r, ref,
                    grant.cohortId(), grant.occurredAt());
            if (result.replayed()) throw new IllegalStateException("unexpected reversal reference collision");
            store.linkReversal(refund.id(), grant.entryId(), result.entry().entryId());
            if (grant.restoreCap()) {
                var release = new CapReleased("cap-" + result.entry().entryId(), "CapReleased", Instant.now(), 1,
                        payment.programId(), payment.memberId(), payment.eventId(), grant.sourceRef(), Math.max(q, r));
                outbox.enqueue("ledger", release.eventType(), "loyalty.ledger.cap_released.v1",
                        String.valueOf(payment.memberId()), release);
            }
            debits.add(result.entry());
        }
        publish(refund, debits);
        return shortfall;
    }

    private static long delta(long granted, long previous, long total, long original) {
        if (original == 0) return granted; // Amountless v1 full reversal.
        return PaymentAmount.target(granted, total, original) - PaymentAmount.target(granted, previous, original);
    }

    /** V1 grants predate payment snapshots. Preserve their full-reversal keys and quarantine amounts. */
    private void legacyOrWaiting(Refund refund) {
        var earned = ledgerPort.findEarnedBySourceEvent(refund.originalId(), refund.customerId());
        if (earned.isEmpty()) {
            if (store.hasRecordedEarn(refund.originalId())) store.resolve(refund, "REJECTED", "CUSTOMER_MISMATCH");
            return;
        }
        if (refund.amount() != null) {
            store.resolve(refund, "REVIEW", "MISSING_ORIGINAL_AMOUNT");
            return;
        }
        earned.stream().map(LedgerEntryView::memberId).distinct().sorted()
                .forEach(id -> members.findByIdForUpdate(id).orElseThrow());
        var grants = earned.stream().collect(Collectors.toMap(LedgerEntryView::entryId,
                entry -> store.legacyGrant(entry.entryId())));
        if (refund.currency() != null && grants.values().stream().anyMatch(g -> !refund.currency().equals(g.currency()))) {
            store.resolve(refund, "REJECTED", "CURRENCY_MISMATCH");
            return;
        }
        if (grants.values().stream().anyMatch(g -> !g.reversed() && g.corrected())) {
            store.resolve(refund, "REVIEW", "CLOSURE_ADJUSTMENT");
            return;
        }
        if (grants.values().stream().anyMatch(g -> !g.reversed() && g.expired() > 0)) {
            store.resolve(refund, "REVIEW", "EXPIRED_POINTS");
            return;
        }
        List<LedgerEntryView> debits = new ArrayList<>();
        for (LedgerEntryView entry : earned) {
            var grant = grants.get(entry.entryId());
            if (grant.reversed()) continue;
            var result = ledger.appendReversed(entry.memberId(), entry.programId(),
                    entry.qualifyingDelta(), entry.redeemableDelta(), entry.sourceRef(), grant.cohortId(), grant.earnedAt());
            if (result.replayed()) continue;
            store.linkReversal(refund.id(), entry.entryId(), result.entry().entryId());
            debits.add(result.entry());
        }
        store.resolve(refund, "APPLIED", debits.isEmpty() ? "ALREADY_REVERSED" : null);
        publish(refund, debits);
    }

    private void publish(Refund refund, List<LedgerEntryView> debits) {
        Map<Long, List<LedgerEntryView>> members = debits.stream().collect(Collectors.groupingBy(LedgerEntryView::memberId));
        for (var group : members.values()) {
            var first = group.getFirst();
            var event = new PointsClawedBack("clawback-" + first.entryId(), "PointsClawedBack",
                    Instant.now(), first.programId(), 1, first.memberId(), refund.reversalId(), refund.originalId(),
                    group.stream().mapToLong(LedgerEntryView::qualifyingDelta).sum(),
                    group.stream().mapToLong(LedgerEntryView::redeemableDelta).sum(),
                    group.stream().map(LedgerEntryView::entryId).toList());
            outbox.enqueue("ledger", event.eventType(), "loyalty.ledger.points_clawed_back.v1",
                    String.valueOf(first.memberId()), event);
        }
    }

    private record CapReleased(String eventId, String eventType, Instant occurredAt, int schemaVersion,
                               long programId, long memberId, String originalEventId, String sourceRef, long points) {}

    private record PointsClawedBack(String eventId, String eventType, Instant occurredAt, long programId,
                                    int schemaVersion, long memberId, String reversalEventId,
                                    String originalEventId, long reversedQualifying,
                                    long reversedRedeemable, List<Long> entryIds) {}
}
