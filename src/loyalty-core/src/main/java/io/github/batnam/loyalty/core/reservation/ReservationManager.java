package io.github.batnam.loyalty.core.reservation;

import io.github.batnam.loyalty.core.config.CoreProperties;
import io.github.batnam.loyalty.core.domain.member.RedeemableBalance;
import io.github.batnam.loyalty.core.domain.member.TcsGracePolicy;
import io.github.batnam.loyalty.core.domain.port.Reservations;
import io.github.batnam.loyalty.core.domain.reservation.Reservation;
import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.event.LedgerEvent;
import io.github.batnam.loyalty.core.job.ProgramExpiryProcessor;
import io.github.batnam.loyalty.core.ledger.AppendResult;
import io.github.batnam.loyalty.core.ledger.EntryType;
import io.github.batnam.loyalty.core.ledger.LedgerService;
import io.github.batnam.loyalty.core.member.Member;
import io.github.batnam.loyalty.core.member.MemberRepository;
import io.github.batnam.loyalty.core.member.MemberStatus;
import io.github.batnam.loyalty.core.outbox.OutboxRelay;
import io.github.batnam.loyalty.core.program.Program;
import io.github.batnam.loyalty.core.program.ProgramRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

/**
 * Reservation Manager — orchestrates the two-phase redemption flow (CONTEXT.md "Redemption",
 * "Reservation"; L3 §3.2) over the {@code Reservations} port. The lifecycle transitions live on the
 * pure {@link Reservation} aggregate; this service supplies the cross-aggregate side effects (the
 * reserve balance gate, the commit's {@code Redeemed} Ledger entry, the outbox events).
 *
 * <p><b>Balance model</b> (CONTEXT.md "Reservation"): a HELD reservation does <i>not</i> mutate
 * {@code member.redeemable_balance}. The reserve gate checks the <i>Effective</i> balance
 * under the Member lock and pins eligible cohorts in FIFO order. Only {@code commit()} writes
 * the {@code Redeemed} Ledger entry that decrements the balance.
 */
@Service
public class ReservationManager {

    private static final Logger log = LoggerFactory.getLogger(ReservationManager.class);

    private final Reservations reservations;
    private final MemberRepository members;
    private final ProgramRepository programs;
    private final LedgerService ledger;
    private final ProgramExpiryProcessor expiry;
    private final OutboxRelay outbox;
    private final int defaultTtlSeconds;
    private final int tcsGraceDays;
    private final String ledgerTopic;

    public ReservationManager(Reservations reservations, MemberRepository members,
                              ProgramRepository programs, LedgerService ledger, OutboxRelay outbox,
                              CoreProperties props, ProgramExpiryProcessor expiry) {
        this.expiry = expiry;
        this.reservations = reservations;
        this.members = members;
        this.programs = programs;
        this.ledger = ledger;
        this.outbox = outbox;
        this.defaultTtlSeconds = props.reservation().defaultTtlSeconds();
        this.tcsGraceDays = props.tcs().graceDays();
        this.ledgerTopic = props.topics().ledgerEvents();
    }

    /** Phase 1 — reserve points. Idempotent on {@code idempotencyKey}. */
    @Transactional
    public Reservation reserve(long memberId, long programId, long points, Long rewardId,
                               Integer ttlSeconds, String idempotencyKey) {
        return reserve(memberId, programId, points, rewardId, ttlSeconds, idempotencyKey, null);
    }

    /** Hold and protect atomically. Only this order may later settle these points. */
    @Transactional
    public Reservation reserveCashback(long memberId, long customerId, long programId, long points,
                                       Long rewardId, Integer ttlSeconds, String orderId) {
        return reserve(memberId, programId, points, rewardId, ttlSeconds, cashbackKey(orderId), customerId);
    }

    private static String cashbackKey(String orderId) {
        if (orderId == null || orderId.isBlank() || orderId.length() > 119) {
            throw CoreException.badRequest("INVALID_ORDER", "cashback order ID required");
        }
        return "cashback:" + orderId;
    }

    /** A missing hold is final only after the same order can no longer be reserved. */
    @Transactional
    public Optional<Reservation> fenceCashback(String orderId) {
        String key = cashbackKey(orderId);
        reservations.lockCashbackOrder(key);
        var existing = reservations.findByIdempotencyKey(key);
        if (existing.isEmpty()) reservations.fence(key);
        return existing;
    }

    private Reservation reserve(long memberId, long programId, long points, Long rewardId,
                                Integer ttlSeconds, String idempotencyKey, Long customerId) {
        if (points <= 0 || (ttlSeconds != null && ttlSeconds <= 0)) {
            throw CoreException.badRequest("INVALID_RESERVATION", "points and TTL must be positive");
        }
        if (idempotencyKey != null && idempotencyKey.startsWith("cashback:")) {
            reservations.lockCashbackOrder(idempotencyKey);
            if (reservations.isFenced(idempotencyKey))
                throw CoreException.conflict("CASHBACK_FENCED", "cashback was cancelled before reservation");
        }
        // Serialise same-member retries before checking the key or computing available points.
        Member member = members.findByIdForUpdate(memberId)
                .orElseThrow(() -> CoreException.notFound("MEMBER_NOT_FOUND", "unknown memberId=" + memberId));

        if (customerId != null && !customerId.equals(member.getCustomerId())) {
            throw CoreException.conflict("CUSTOMER_MISMATCH", "member belongs to another customer");
        }
        if (idempotencyKey != null) {
            var existing = reservations.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                Reservation held = existing.get();
                if (held.memberId() != memberId || held.programId() != programId || held.points() != points
                        || !Objects.equals(held.rewardId(), rewardId)) {
                    throw CoreException.conflict("IDEMPOTENCY_CONFLICT", "key belongs to another reservation");
                }
                return held;
            }
        }
        if (!member.getProgramId().equals(programId) || member.getStatus() != MemberStatus.ACTIVE) {
            throw CoreException.conflict("MEMBER_INACTIVE", "active membership required for redemption");
        }

        // T&Cs re-acceptance gate (CONTEXT.md "T&Cs Version"): a Member behind on the current version
        // cannot redeem — in grace (earn still allowed) and after the window both forbid redeem.
        Program program = programs.findById(programId)
                .orElseThrow(() -> CoreException.notFound("PROGRAM_NOT_FOUND", "unknown programId=" + programId));
        Instant now = Instant.now();
        if (TcsGracePolicy.redeemBlocked(member.getTcsVersionAccepted(), program.getCurrentTcsVersion(),
                program.getTcsVersionEffectiveAt(), now, tcsGraceDays)) {
            throw CoreException.conflict("TCS_REACCEPTANCE_REQUIRED",
                    "member must re-accept T&Cs version " + program.getCurrentTcsVersion()
                            + " before redeeming");
        }

        long unavailable = reservations.unavailablePoints(memberId, now);
        if (!RedeemableBalance.canRedeem(member.getRedeemableBalance(), unavailable, points)) {
            throw CoreException.conflict("BALANCE_INSUFFICIENT",
                    "effective balance "
                            + RedeemableBalance.effective(member.getRedeemableBalance(), unavailable)
                            + " < requested " + points);
        }

        long ttl = ttlSeconds != null ? ttlSeconds : defaultTtlSeconds;
        Instant heldUntil = now.plus(ttl, ChronoUnit.SECONDS);
        Reservation r = reservations.save(
                Reservation.hold(memberId, programId, points, rewardId, idempotencyKey, heldUntil, now));
        if (customerId != null) {
            r.protectCashback();
            r = reservations.save(r);
        }
        log.debug("reserved reservationId={} memberId={} points={}", r.reservationId(), memberId, points);
        return r;
    }

    @Transactional(readOnly = true)
    public Reservation cashbackHold(String orderId) {
        return reservations.findByIdempotencyKey("cashback:" + orderId)
                .orElseThrow(() -> CoreException.notFound("RESERVATION_NOT_FOUND", "unknown payout order"));
    }

    /** Outcome of a commit: the committed reservation plus the Redeemed Ledger entry it wrote. */
    public record CommitResult(Reservation reservation, Long ledgerEntryId) {
    }

    /** Phase 2a — commit: write the {@code Redeemed} Ledger entry. Idempotent on the reservation. */
    @Transactional
    public CommitResult commit(long reservationId, String externalRef) {
        return commit(reservationId, externalRef, null);
    }

    /** A tier boost must grant qualifying points in the very same transaction as the debit. */
    @Transactional
    public CommitResult commit(long reservationId, String externalRef, Long qualifyingDelta) {
        return commit(reservationId, externalRef, qualifyingDelta, null);
    }

    @Transactional
    public CommitResult commit(long reservationId, String externalRef, Long qualifyingDelta, String orderId) {
        Reservation r = reservations.findForUpdate(reservationId)
                .orElseThrow(() -> CoreException.notFound("RESERVATION_NOT_FOUND", "id=" + reservationId));
        if (orderId != null && (qualifyingDelta != null || externalRef == null || externalRef.isBlank())) {
            throw CoreException.badRequest("INVALID_SETTLEMENT", "cashback requires a payment reference only");
        }
        checkOrder(r, orderId);
        if (r.isCommitted()) {
            return new CommitResult(r, ledger.redeemedEntryId("reservation-" + reservationId));
        }
        if (!r.isHeld() && !r.isReconciling()) {
            throw CoreException.conflict("RESERVATION_NOT_HELD", "status=" + r.status());
        }
        members.findByIdForUpdate(r.memberId()).orElseThrow();
        if (r.isHeld() && !r.heldUntil().isAfter(Instant.now())) {
            throw CoreException.conflict("RESERVATION_EXPIRED", "reservation expired before commit");
        }
        if (qualifyingDelta != null && qualifyingDelta <= 0) {
            throw CoreException.badRequest("INVALID_TIER_BOOST", "qualifyingDelta must be positive");
        }
        AppendResult redeemed = ledger.appendRedeemed(
                r.memberId(), r.programId(), r.points(), "reservation-" + reservationId, reservations.allocations(reservationId));
        if (qualifyingDelta != null) {
            ledger.appendEarn(r.memberId(), r.programId(), "tierboost-reservation-" + reservationId,
                    qualifyingDelta, 0, "TIER_BOOST", null, Instant.now());
        }
        r.commit(externalRef);
        reservations.save(r);
        outbox.enqueue("ledger", "loyalty.ledger.RedemptionCommitted", ledgerTopic,
                String.valueOf(r.memberId()),
                LedgerEvent.of("RedemptionCommitted", r.memberId(), r.programId(),
                        redeemed.entry().entryId(), EntryType.Redeemed, 0, -r.points(),
                        "reservation-" + reservationId, Instant.now()));
        log.debug("committed reservationId={} ledgerEntryId={}", reservationId, redeemed.entry().entryId());
        return new CommitResult(r, redeemed.entry().entryId());
    }

    /** Phase 2b — release the hold and expire any points now due. Idempotent. Also used by the TTL Sweeper. */
    @Transactional
    public Reservation release(long reservationId, String reason) {
        return release(reservationId, reason, null);
    }

    private static void checkOrder(Reservation r, String orderId) {
        if (r.isReconciling() && orderId == null
                || orderId != null && (!("cashback:" + orderId).equals(r.idempotencyKey()) || r.isHeld())) {
            throw CoreException.conflict("ORDER_MISMATCH", "cashback order does not match the reservation");
        }
    }

    @Transactional
    public Reservation release(long reservationId, String reason, String orderId) {
        Reservation r = reservations.findForUpdate(reservationId)
                .orElseThrow(() -> CoreException.notFound("RESERVATION_NOT_FOUND", "id=" + reservationId));
        checkOrder(r, orderId);
        if (r.isReleased()) {
            return r;   // idempotent replay
        }
        if (!r.isHeld() && !r.isReconciling()) {
            throw CoreException.conflict("RESERVATION_NOT_HELD", "status=" + r.status());
        }
        members.findByIdForUpdate(r.memberId()).orElseThrow();
        r.release();
        reservations.save(r);
        expiry.expireForMember(r.programId(), r.memberId(), Instant.now());
        outbox.enqueue("ledger", "loyalty.ledger.ReservationReleased", ledgerTopic,
                String.valueOf(r.memberId()),
                LedgerEvent.of("ReservationReleased", r.memberId(), r.programId(), reservationId,
                        EntryType.Redeemed, 0, 0, "reservation-" + reservationId, Instant.now()));
        log.debug("released reservationId={} reason={}", reservationId, reason);
        return r;
    }
}
