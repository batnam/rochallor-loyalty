package io.github.batnam.loyalty.earning.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** A complete evaluation, including zero-grant outcomes. Amount uses the v1 event's currency units. */
public record LedgerEarnRequest(String eventId, long customerId, long memberId, long programId,
                                String earnSourceCode, BigDecimal amount, String currency, Instant occurredAt,
                                List<Grant> grants, List<Long> targetPrograms,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               Boolean partial) {
    public LedgerEarnRequest(String eventId, long customerId, long memberId, long programId, String earnSourceCode,
                            BigDecimal amount, String currency, Instant occurredAt, List<Grant> grants, List<Long> targetPrograms) {
        this(eventId, customerId, memberId, programId, earnSourceCode, amount, currency, occurredAt, grants, targetPrograms, null);
    }

    public long qualifyingTotal() {
        return grants.stream().mapToLong(Grant::qualifyingDelta).reduce(0L, Math::addExact);
    }

    public long redeemableTotal() {
        return grants.stream().mapToLong(Grant::redeemableDelta).reduce(0L, Math::addExact);
    }

    public record Recovery(boolean floorQualifying, boolean floorRedeemable, boolean restoreCap) {}

    public record Grant(String sourceRef, long qualifyingDelta, long redeemableDelta, boolean proportional,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                        Recovery recovery,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                        Integer expiryMonths) {
        public Grant(String sourceRef, long qualifyingDelta, long redeemableDelta, boolean proportional) {
            this(sourceRef, qualifyingDelta, redeemableDelta, proportional, null, null);
        }
    }
}
