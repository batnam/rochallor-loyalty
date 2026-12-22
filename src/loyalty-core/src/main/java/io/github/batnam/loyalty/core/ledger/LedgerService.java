package io.github.batnam.loyalty.core.ledger;

import io.github.batnam.loyalty.core.domain.ledger.LedgerEntryView;
import io.github.batnam.loyalty.core.domain.member.Member;
import io.github.batnam.loyalty.core.domain.port.Ledger;
import io.github.batnam.loyalty.core.domain.port.Members;
import io.github.batnam.loyalty.core.domain.tier.TierLadder;
import io.github.batnam.loyalty.core.program.ProgramConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;

/**
 * The Ledger Service (Write) — the application orchestrator for every Point Ledger append
 * (Earned / Redeemed / Expired / Adjusted). Onion path: each method locks the Member, checks
 * idempotency via the {@code Ledger} port, then mutates and saves the pure {@link Member} aggregate through the
 * {@code Members} port within one transaction. The {@code :infra} adapter owns the row lock, the
 * single-writer balance/cohort/tier flush (invariant P5), Ledger immutability, and the outbox drain —
 * this class holds no persistence concerns of its own.
 *
 * <p>Idempotency: {@code (sourceRef, entryType)} is unique; a replay returns the original entry view
 * as a silent no-op.
 */
@Service
public class LedgerService {

    private static final Logger log = LoggerFactory.getLogger(LedgerService.class);

    private final ProgramConfigService programConfig;
    private final Members memberPort;
    private final Ledger ledgerPort;

    private final ZoneId zone;

    public LedgerService(ProgramConfigService programConfig, Members memberPort, Ledger ledgerPort,
            @Value("${bank.zone:UTC}") String zone) {
        this.zone = ZoneId.of(zone);
        this.programConfig = programConfig;
        this.memberPort = memberPort;
        this.ledgerPort = ledgerPort;
    }

    /** Append an {@code Earned} entry for a matched rule fire (called by loyalty-earning). */
    @Transactional
    public AppendResult appendEarn(long memberId, long programId, String sourceRef,
                                   long qualifyingDelta, long redeemableDelta, String earnSourceCode,
                                   String currency, Instant occurredAt) {
        return appendEarn(memberId, programId, sourceRef, qualifyingDelta, redeemableDelta, earnSourceCode,
                currency, occurredAt, null, null);
    }

    @Transactional
    public AppendResult appendEarn(long memberId, long programId, String sourceRef,
                                   long qualifyingDelta, long redeemableDelta, String earnSourceCode,
                                   String currency, Instant occurredAt, String tierAtEvent, Integer approvedExpiry) {
        Member member = memberPort.loadForUpdate(memberId);
        Optional<LedgerEntryView> existing = ledgerPort.findExisting(sourceRef, d(EntryType.Earned));
        if (existing.isPresent()) {
            return new AppendResult(existing.get(), true);
        }
        Instant earnedAt = occurredAt != null ? occurredAt : Instant.now();

        int expiryMonths = approvedExpiry != null ? approvedExpiry : programConfig.effectiveExpiryMonths(programId,
                tierAtEvent != null ? tierAtEvent : member.currentTierCode());
        member.appendEarn(qualifyingDelta, redeemableDelta, sourceRef, earnSourceCode, currency,
                earnedAt, tierLadder(programId), expiryMonths, zone);
        memberPort.save(member);

        LedgerEntryView saved = requireView(sourceRef, EntryType.Earned);
        log.debug("appended Earned entryId={} memberId={} +{}", saved.entryId(), memberId, redeemableDelta);
        return new AppendResult(saved, false);
    }

    public long redeemedEntryId(String sourceRef) {
        return requireView(sourceRef, EntryType.Redeemed).entryId();
    }

    /** Append a {@code Redeemed} entry on reservation commit; the aggregate consumes cohorts FIFO. */
    @Transactional
    public AppendResult appendRedeemed(long memberId, long programId, long points, String sourceRef,
                                       Map<Long, Long> allocation) {
        Member member = memberPort.loadForUpdate(memberId, !allocation.isEmpty());
        Optional<LedgerEntryView> existing = ledgerPort.findExisting(sourceRef, d(EntryType.Redeemed));
        if (existing.isPresent()) {
            return new AppendResult(existing.get(), true);
        }
        member.appendRedeemed(points, sourceRef, Instant.now(), allocation);
        memberPort.save(member);
        return new AppendResult(requireView(sourceRef, EntryType.Redeemed), false);
    }

    /** Append an {@code Expired} entry for an unconsumed expired cohort (called by the Expiry Job). */
    @Transactional
    public AppendResult appendExpired(long memberId, long programId, long qualifying, long amount, String sourceRef) {
        Member member = memberPort.loadForUpdate(memberId);
        Optional<LedgerEntryView> existing = ledgerPort.findExisting(sourceRef, d(EntryType.Expired));
        if (existing.isPresent()) {
            return new AppendResult(existing.get(), true);
        }
        member.appendExpired(qualifying, amount, sourceRef, Instant.now(), tierLadder(programId));
        memberPort.save(member);
        return new AppendResult(requireView(sourceRef, EntryType.Expired), false);
    }

    /**
     * Append a {@code Reversed} entry that claws back a prior {@code Earned} posting after a payment
     * reversal. Reuses the SAME {@code sourceRef} as the original Earned entry — {@code (sourceRef,
     * Reversed)} is unique, so replays are a silent no-op. {@code qualifyingDelta}/{@code redeemableDelta}
     * are the ORIGINAL positive deltas; the aggregate subtracts them (balance may go negative).
     */
    @Transactional
    public AppendResult appendReversed(long memberId, long programId, long qualifyingDelta,
                                       long redeemableDelta, String sourceRef) {
        return appendReversed(memberId, programId, qualifyingDelta, redeemableDelta, sourceRef, null, Instant.now());
    }

    /** Attribute a linked reversal to the original qualifying window. The ledger records creation time separately. */
    @Transactional
    public AppendResult appendReversed(long memberId, long programId, long qualifyingDelta, long redeemableDelta,
                                       String sourceRef, Long cohortId, Instant earnedAt) {
        Member member = memberPort.loadForUpdate(memberId, redeemableDelta > 0);
        Optional<LedgerEntryView> existing = ledgerPort.findExisting(sourceRef, d(EntryType.Reversed));
        if (existing.isPresent()) {
            return new AppendResult(existing.get(), true);
        }
        member.appendReversed(qualifyingDelta, redeemableDelta, sourceRef, earnedAt, tierLadder(programId), cohortId);
        memberPort.save(member);
        return new AppendResult(requireView(sourceRef, EntryType.Reversed), false);
    }

    /** Append an {@code Adjusted} entry from a confirmed approval request (Maker-Checker via BEP). */
    @Transactional
    public AppendResult appendAdjusted(long memberId, long programId, long qualifyingDelta,
                                       long redeemableDelta, String reason, Long approvalRequestId,
                                       String sourceRef, Long originalCohortId) {
        Member member = memberPort.loadForUpdate(memberId, originalCohortId != null);
        Optional<LedgerEntryView> existing = ledgerPort.findExisting(sourceRef, d(EntryType.Adjusted));
        if (existing.isPresent()) {
            return new AppendResult(existing.get(), true);
        }
        member.appendAdjusted(qualifyingDelta, redeemableDelta, reason, approvalRequestId, sourceRef,
                Instant.now(), tierLadder(programId), originalCohortId);
        memberPort.save(member);
        return new AppendResult(requireView(sourceRef, EntryType.Adjusted), false);
    }

    /** Build the pure-domain Tier Ladder for a Program from the seeded Tier config. */
    private TierLadder tierLadder(long programId) {
        return TierLadder.of(programConfig.tierLadder(programId).stream()
                .map(t -> new TierLadder.TierRung(t.getTierCode(), t.getOrdinal(), t.getQualifyingThreshold()))
                .toList());
    }

    /** Read back the just-written (or pre-existing) entry as a pure view via the Ledger port. */
    private LedgerEntryView requireView(String sourceRef, EntryType type) {
        return ledgerPort.findExisting(sourceRef, d(type))
                .orElseThrow(() -> new IllegalStateException(
                        "ledger entry not persisted sourceRef=" + sourceRef + " type=" + type));
    }

    /** App→domain EntryType (the domain port speaks the pure enum). */
    private static io.github.batnam.loyalty.core.domain.ledger.EntryType d(EntryType type) {
        return io.github.batnam.loyalty.core.domain.ledger.EntryType.valueOf(type.name());
    }
}
