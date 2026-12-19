package io.github.batnam.loyalty.core.api.dto;

import io.github.batnam.loyalty.core.member.Member;
import io.github.batnam.loyalty.core.member.MemberStatus;

import java.math.BigDecimal;
import java.time.Instant;

/** Membership + projection DTOs. */
public final class MemberDtos {

    private MemberDtos() {
    }

    public record OptInRequest(Long programId, Long customerId, Integer tcsVersionAccepted) {
    }

    /** Body of the {@code tcs-acceptance} endpoint: the T&Cs version the Member is re-accepting. */
    public record TcsAcceptanceRequest(int acceptedVersion) {
    }

    public record MemberResponse(
            Long memberId, Long programId, Long customerId, MemberStatus status,
            long redeemableBalance, long qualifyingBalance, String tierCode) {

        public static MemberResponse from(Member m) {
            return new MemberResponse(m.getMemberId(), m.getProgramId(), m.getCustomerId(), m.getStatus(),
                    m.getRedeemableBalance(), m.getQualifyingBalance(), m.getCurrentTierCode());
        }
    }

    /**
     * Lightweight resolution of {@code (programId, customerId)} to a Member, used by
     * {@code loyalty-earning}'s Member Resolver to turn a customer-scoped EarnEvent into a memberId
     * before calling the Ledger API. PII-free.
     */
    public record MemberLookupResponse(Long memberId, Long programId, MemberStatus status,
                                       BigDecimal earnMultiplier, String tierCode, Instant activeSince) {
        public static MemberLookupResponse from(Member m, BigDecimal earnMultiplier) {
            return new MemberLookupResponse(m.getMemberId(), m.getProgramId(), m.getStatus(), earnMultiplier, m.getCurrentTierCode(), m.getEnrolledAt());
        }
    }

    public record TierRef(long tierId, String name) {}

    public record MemberProjectionResponse(
            Long memberId, Long programId, String programCode, long redeemableBalance,
            long effectiveRedeemableBalance, long qualifyingBalance, String tierCode, Integer tierOrdinal, MemberStatus status,
            Integer tcsVersionAccepted, String eligibilityStatus, TierRef tier, TierRef nextTier,
            Long pointsToNextTier, float progressPercent, Instant asOf, int tenureDays) {}

}
