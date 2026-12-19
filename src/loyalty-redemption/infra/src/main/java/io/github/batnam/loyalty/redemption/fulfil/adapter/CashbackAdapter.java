package io.github.batnam.loyalty.redemption.fulfil.adapter;

import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import io.github.batnam.loyalty.redemption.fulfil.FulfillmentAdapter;
import io.github.batnam.loyalty.redemption.fulfil.RewardType;
import io.github.batnam.loyalty.redemption.fulfil.SagaContext;
import io.github.batnam.loyalty.redemption.fulfil.PayoutProvider;
import io.github.batnam.loyalty.redemption.fulfil.PayoutProvider.DisburseResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import java.util.function.Supplier;

/** Only a definitive bank decision allows a protected reservation to be settled. */
@Component
public class CashbackAdapter implements FulfillmentAdapter {

    private static final Logger log = LoggerFactory.getLogger(CashbackAdapter.class);

    private final PayoutProvider paymentHub;

    public CashbackAdapter(PayoutProvider paymentHub) {
        this.paymentHub = paymentHub;
    }

    @Override
    public RewardType supportedType() {
        return RewardType.CASHBACK;
    }

    @Override
    public FulfilmentResult fulfil(SagaContext ctx) {
        return prepare(ctx).get();
    }

    /** Resolve the beneficiary before the saga claims the one and only bank submission. */
    public Supplier<FulfilmentResult> prepare(SagaContext ctx) {
        String orderId = ctx.orderId();
        if (ctx.param("amountMinor") instanceof Long minor) {
            var customer = paymentHub.resolve(ctx.customerId());
            return () -> outcome(orderId, false, () -> paymentHub.disburseMinor(orderId, customer,
                    ctx.accountNumber(), minor, (String) ctx.param("currency")));
        }
        return () -> outcome(orderId, true, () -> paymentHub.disburse(orderId, ctx.customerId(), ctx.accountNumber(),
                (Long) ctx.param("amount"), (String) ctx.param("currency")));
    }

    public FulfilmentResult lookup(String orderId) {
        return outcome(orderId, false, () -> paymentHub.lookup(orderId));
    }

    private FulfilmentResult outcome(String orderId, boolean allowLegacyReceipt, Supplier<DisburseResponse> request) {
        try {
            DisburseResponse result = request.get();
            if (result != null) {
                boolean matched = orderId.equals(result.orderId());
                boolean legacy = allowLegacyReceipt && result.orderId() == null && result.status() == null;
                String ref = result.externalRef();
                if ("DECLINED".equals(result.status()) && ref == null && matched) {
                    return FulfilmentResult.failure("CASHBACK_DECLINED");
                }
                // The legacy synchronous contract only returned an externalRef.
                if (ref != null && !ref.isBlank() && ref.length() <= 255
                        && (legacy || matched && "PAID".equals(result.status()))) {
                    return FulfilmentResult.success(ref);
                }
            }
        } catch (RestClientException e) {
            // Response bodies can contain account data.
            log.warn("Unconfirmed payout order={} cause={}", orderId, e.getClass().getSimpleName());
        }
        return FulfilmentResult.pending(orderId);
    }
}
