package io.github.batnam.loyalty.earning.dsl;

/**
 * The result of evaluating one Earning Rule against one event: the points to award to each balance.
 * A proportional award allows refunds based on the amount after caps.
 */
public record EarnOutcome(long qualifyingDelta, long redeemableDelta, boolean proportional) {

    public static final EarnOutcome ZERO = new EarnOutcome(0, 0, true);

    public boolean isZero() {
        return qualifyingDelta == 0 && redeemableDelta == 0;
    }
}
