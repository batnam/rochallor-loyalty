package io.github.batnam.loyalty.redemption.saga;

import java.util.UUID;

/** The worker supplies only the pinned workflow identity and the requested settlement branch. */
public interface VoucherSettlement {
    void settleVoucher(UUID reference, String instanceId, boolean commit);
}
