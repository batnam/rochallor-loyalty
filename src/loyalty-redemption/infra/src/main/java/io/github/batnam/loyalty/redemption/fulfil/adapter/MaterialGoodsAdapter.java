package io.github.batnam.loyalty.redemption.fulfil.adapter;

import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import io.github.batnam.loyalty.redemption.fulfil.FulfillmentAdapter;
import io.github.batnam.loyalty.redemption.fulfil.RewardType;
import io.github.batnam.loyalty.redemption.fulfil.SagaContext;
import org.springframework.stereotype.Component;

@Component
public class MaterialGoodsAdapter implements FulfillmentAdapter {

    @Override
    public RewardType supportedType() {
        return RewardType.MATERIAL_GOODS;
    }

    @Override
    public FulfilmentResult fulfil(SagaContext ctx) {
        // A synthetic reference must never trigger a debit without a provider.
        return FulfilmentResult.failure("PROVIDER_UNAVAILABLE");
    }
}
