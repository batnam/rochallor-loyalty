package io.github.batnam.loyalty.redemption.saga;

import io.github.batnam.loyalty.redemption.error.RedemptionException;
import io.github.batnam.loyalty.redemption.fulfil.PayoutProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;

/** The bank validates account ownership and consumes one proof against this business instruction. */
@Component
public class StepUpVerifier {
    private final PayoutProvider provider;
    private final RestClient bank;

    public StepUpVerifier(PayoutProvider provider, @Value("${bank.iam.base-url:}") String url,
                          @Value("${bank.iam.service-key:}") String key) {
        this.provider = provider;
        if (url.isBlank() != key.isBlank()) throw new IllegalArgumentException("incomplete bank IAM configuration");
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(3000);
        bank = url.isBlank() ? null : RestClient.builder().baseUrl(url).defaultHeader("X-Service-Key", key)
                .requestFactory(factory).build();
    }

    private record Decision(boolean authorized) {}

    void verify(CashbackOrder order, String account, long program, long reward, int revision,
                long points, String key, String proof) {
        if (bank == null) return;
        if (proof == null || proof.isBlank()) throw denied();
        try {
            var customer = provider.resolve(order.customerId());
            var claims = Map.of("source", customer.source(), "externalId", customer.externalId(),
                    "account", account, "program", program, "reward", reward, "revision", revision,
                    "points", points, "amountMinor", order.amount(), "currency", order.currency());
            var result = bank.post().uri("/step").body(Map.of("key", key, "token", proof, "claims", claims))
                    .retrieve().body(Decision.class);
            if (result == null || !result.authorized()) throw denied();
        } catch (RestClientException unavailable) {
            throw new RedemptionException(HttpStatus.SERVICE_UNAVAILABLE, "STEP_UP_UNAVAILABLE",
                    "transaction authorization unavailable");
        }
    }

    private static RedemptionException denied() {
        return new RedemptionException(HttpStatus.FORBIDDEN, "STEP_UP_REQUIRED", "transaction authorization required");
    }
}
