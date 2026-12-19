package io.github.batnam.loyalty.core.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** All grants for one completed rule evaluation, including an empty evaluation. */
public record EarnEventRequest(String eventId, long customerId, long memberId, long programId,
                               String earnSourceCode, BigDecimal amount, String currency, Instant occurredAt,
                               List<Grant> grants, List<Long> targetPrograms,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               Boolean partial) {
    public EarnEventRequest(String eventId, long customerId, long memberId, long programId, String earnSourceCode,
                            BigDecimal amount, String currency, Instant occurredAt, List<Grant> grants, List<Long> targetPrograms) {
        this(eventId, customerId, memberId, programId, earnSourceCode, amount, currency, occurredAt, grants, targetPrograms, null);
    }

    public EarnEventRequest(String eventId, long customerId, long memberId, long programId, String earnSourceCode,
                            BigDecimal amount, String currency, Instant occurredAt, List<Grant> grants) {
        this(eventId, customerId, memberId, programId, earnSourceCode, amount, currency, occurredAt, grants, null);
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
