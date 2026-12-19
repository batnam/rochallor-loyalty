package io.github.batnam.loyalty.redemption.fulfil;

/** A bank order is unique across submission, uncertain outcomes and all status checks. */
public interface PayoutProvider {
    record Customer(long customerId, String source, String externalId) {}
    record DisburseResponse(String orderId, String status, String externalRef) {}

    Customer resolve(long customerId);

    DisburseResponse disburse(String orderId, long customerId, String accountNumber, long amount, String currency);

    DisburseResponse disburseMinor(String orderId, Customer customer, String accountNumber, long amount, String currency);

    DisburseResponse lookup(String orderId);
}
