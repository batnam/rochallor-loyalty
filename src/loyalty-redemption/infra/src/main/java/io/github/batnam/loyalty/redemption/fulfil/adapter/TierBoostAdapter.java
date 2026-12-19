package io.github.batnam.loyalty.redemption.fulfil.adapter;

import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import io.github.batnam.loyalty.redemption.fulfil.FulfillmentAdapter;
import io.github.batnam.loyalty.redemption.fulfil.RewardType;
import io.github.batnam.loyalty.redemption.fulfil.SagaContext;
import org.springframework.stereotype.Component;

@Component
public class TierBoostAdapter implements FulfillmentAdapter {

    @Override
    public RewardType supportedType() {
        return RewardType.TIER_BOOST;
    }

    @Override
    public FulfilmentResult fulfil(SagaContext ctx) {
        Object delta = ctx.param("qualifyingDelta");
        if (!(delta instanceof Integer || delta instanceof Long) || ((Number) delta).longValue() <= 0) {
            return FulfilmentResult.failure("INVALID_TIER_BOOST");
        }
        // Core posts this grant only if the reservation can still be committed.
        return FulfilmentResult.tierBoost("tierboost-" + ctx.sagaId(), ((Number) delta).longValue());
    }
}
