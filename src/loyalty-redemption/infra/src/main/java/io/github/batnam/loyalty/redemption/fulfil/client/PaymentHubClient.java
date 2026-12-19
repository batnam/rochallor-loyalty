package io.github.batnam.loyalty.redemption.fulfil.client;

import io.github.batnam.loyalty.redemption.fulfil.PayoutProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Thin client to the external Payment Hub used by {@code CashbackAdapter} (L3 §3.2). Disburses a cash
 * amount to a specific CASA and returns the Hub's disbursement reference (the saga's externalRef).
 * In-cluster this is mTLS; for local/test it is plain HTTP and stubbed by WireMock.
 *
 * <p>The Payment Hub is a Host Bank capability and only understands bank identifiers: it routes the
 * credit by {@code customerId} (the bank's CIF) and {@code accountNumber} (the target CASA — one CIF
 * may own several). It never sees Loyalty's internal {@code memberId}.
 */
@Component
public class PaymentHubClient implements PayoutProvider {

    private final RestClient http;
    private final RestClient core;

    public PaymentHubClient(@Qualifier("paymentHubRestClient") RestClient paymentHubRestClient,
                            @Qualifier("coreRestClient") RestClient core) {
        this.core = core;
        this.http = paymentHubRestClient;
    }

    public DisburseResponse disburse(String orderId, long customerId, String accountNumber, long amount,
                                      String currency) {
        return http.post().uri("/disbursements")
                .header("Idempotency-Key", orderId)
                .body(new DisburseRequest(orderId, customerId, accountNumber, amount, currency))
                .retrieve().body(DisburseResponse.class);
    }

    public Customer resolve(long customerId) {
        var customer = core.get().uri("/v2/customer-identities/{id}", customerId).retrieve().body(Customer.class);
        if (customer == null || customer.customerId() != customerId || customer.source() == null
                || customer.source().isBlank() || customer.externalId() == null || customer.externalId().isBlank()) {
            throw new org.springframework.web.client.RestClientException("missing payout identity");
        }
        return customer;
    }

    public DisburseResponse disburseMinor(String orderId, Customer customer, String accountNumber, long amount,
                                          String currency) {
        // The bank must verify the account belongs to this external customer before booking.
        return http.post().uri("/v2/disbursements")
                .header("Idempotency-Key", orderId)
                .body(new ExternalDisbursement(orderId, customer.source(), customer.externalId(),
                        accountNumber, amount, currency))
                .retrieve().body(DisburseResponse.class);
    }

    public DisburseResponse lookup(String orderId) {
        return http.get().uri("/disbursements/{id}", orderId).retrieve().body(DisburseResponse.class);
    }

    private record ExternalDisbursement(String orderId, String source, String externalId, String accountNumber,
                                        long amountMinor, String currency) {}

    public record DisburseRequest(String orderId, long customerId, String accountNumber, long amount, String currency) {}
}
