package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.api.dto.ReservationDtos.CommitRequest;
import io.github.batnam.loyalty.core.api.dto.ReservationDtos.ReleaseRequest;
import io.github.batnam.loyalty.core.api.dto.ReservationDtos.ReservationRequest;
import io.github.batnam.loyalty.core.api.dto.ReservationDtos.ReservationResponse;
import io.github.batnam.loyalty.core.domain.reservation.Reservation;
import io.github.batnam.loyalty.core.reservation.ReservationManager;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reservation API (loyalty-core.yaml, tag Reservations). Internal-only — the two-phase redemption
 * flow called by {@code loyalty-redemption}'s Saga: reserve → commit / release.
 */
@RestController
@RequestMapping("/reservations")
public class ReservationController {

    private final ReservationManager reservations;

    public ReservationController(ReservationManager reservations) {
        this.reservations = reservations;
    }

    @PostMapping
    public ResponseEntity<ReservationResponse> reserve(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ReservationRequest req) {
        Reservation r = reservations.reserve(
                req.memberId(), req.programId(), req.points(), req.rewardId(), req.ttlSeconds(), idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(ReservationResponse.from(r));
    }

    @GetMapping("/cashback/{orderId}")
    public ReservationResponse cashbackHold(@PathVariable String orderId) {
        return ReservationResponse.from(reservations.cashbackHold(orderId));
    }

    public record CashbackFence(String orderId, String status, ReservationResponse reservation) {}

    @PostMapping("/cashback/{orderId}/fence")
    public CashbackFence fenceCashback(@PathVariable String orderId) {
        return reservations.fenceCashback(orderId)
                .map(r -> new CashbackFence(orderId, "EXISTS", ReservationResponse.from(r)))
                .orElseGet(() -> new CashbackFence(orderId, "FENCED", null));
    }

    @PostMapping("/cashback")
    public ResponseEntity<ReservationResponse> cashback(
            @RequestHeader("X-Cashback-Order") String orderId,
            @RequestHeader("X-Customer-Id") long customerId,
            @RequestBody ReservationRequest req) {
        Reservation r = reservations.reserveCashback(req.memberId(), customerId, req.programId(),
                req.points(), req.rewardId(), req.ttlSeconds(), orderId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ReservationResponse.from(r));
    }

    @PostMapping("/{reservationId}/commit")
    public ReservationResponse commit(@PathVariable long reservationId, @RequestBody CommitRequest req,
                                      @RequestHeader(value = "X-Cashback-Order", required = false) String orderId) {
        var committed = reservations.commit(reservationId, req.externalRef(), req.qualifyingDelta(), orderId);
        return ReservationResponse.from(committed.reservation(), committed.ledgerEntryId());
    }

    @PostMapping("/{reservationId}/release")
    public ReservationResponse release(@PathVariable long reservationId,
                                       @RequestBody(required = false) ReleaseRequest req,
                                       @RequestHeader(value = "X-Cashback-Order", required = false) String orderId) {
        String reason = req != null ? req.reason() : null;
        return ReservationResponse.from(reservations.release(reservationId, reason, orderId));
    }
}
