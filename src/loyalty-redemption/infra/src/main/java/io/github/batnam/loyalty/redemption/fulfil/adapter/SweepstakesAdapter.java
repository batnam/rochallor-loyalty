package io.github.batnam.loyalty.redemption.fulfil.adapter;

import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import io.github.batnam.loyalty.redemption.fulfil.FulfillmentAdapter;
import io.github.batnam.loyalty.redemption.fulfil.RewardType;
import io.github.batnam.loyalty.redemption.fulfil.SagaContext;
import io.github.batnam.loyalty.redemption.fulfil.client.CampaignClient;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.stereotype.Component;

/**
 * Synchronous Sweepstakes adapter (L3 §3.2): records a drawing entry in {@code loyalty-campaign} instead
 * of disbursing — same reserve→fulfil→commit shape as Cashback. {@code drawingId} comes from the
 * Reward's fulfillment params. Transport failures propagate for retry with the original saga key.
 */
@Component
public class SweepstakesAdapter implements FulfillmentAdapter {

    private final CampaignClient campaign;

    public SweepstakesAdapter(CampaignClient campaign) {
        this.campaign = campaign;
    }

    @Override
    public RewardType supportedType() {
        return RewardType.SWEEPSTAKES;
    }

    @Override
    public FulfilmentResult fulfil(SagaContext ctx) {
        long drawingId = asLong(ctx.param("drawingId"));
        String idempotencyKey = CampaignClient.key(ctx.sagaId(), drawingId);
        try {
            String ref = campaign.recordEntry(drawingId, ctx.programId(), ctx.memberId(), ctx.sagaId(), idempotencyKey, weight(ctx));
            return FulfilmentResult.success(ref);
        } catch (HttpClientErrorException.Conflict | HttpClientErrorException.NotFound rejected) {
            return FulfilmentResult.failure("DRAWING_REJECTED");
        }
    }

    private static long asLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        throw new IllegalArgumentException("sweepstakes reward requires a numeric 'drawingId' fulfillment param");
    }

    /** Optional per-entry weight from the Reward's fulfillment params; null unless the Drawing is WEIGHTED. */
    private static Integer weight(SagaContext ctx) {
        return ctx.param("weight") instanceof Number n ? n.intValue() : null;
    }
}
