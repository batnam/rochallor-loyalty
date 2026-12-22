package io.github.batnam.loyalty.core.domain.member;

/** Ledger balance less active holds and unprotected points due for expiry. */
public final class RedeemableBalance {

    private RedeemableBalance() {
    }

    /** {@code redeemable_balance − unavailable}. May be negative. */
    public static long effective(long redeemableBalance, long unavailable) {
        return redeemableBalance - unavailable;
    }

    /** Whether {@code points} can be reserved against the effective balance. */
    public static boolean canRedeem(long redeemableBalance, long unavailable, long points) {
        return effective(redeemableBalance, unavailable) >= points;
    }
}
