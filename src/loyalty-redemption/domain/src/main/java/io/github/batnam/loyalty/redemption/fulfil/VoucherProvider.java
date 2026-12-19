package io.github.batnam.loyalty.redemption.fulfil;

import java.util.Optional;

public interface VoucherProvider {
    String provision(String sku, String customerRef);

    boolean supportsLookup();

    /** Only a confirmed, correlated result may resolve a saga. */
    Optional<PartnerOutcome> lookup(String externalRef);
}
