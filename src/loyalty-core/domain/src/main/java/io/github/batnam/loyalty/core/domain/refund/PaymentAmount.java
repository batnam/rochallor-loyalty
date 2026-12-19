package io.github.batnam.loyalty.core.domain.refund;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Currency;

/** v1 transmits currency units. Refunds use an exact integer ratio in minor units. */
public final class PaymentAmount {
    private PaymentAmount() {}

    public static Long minor(BigDecimal amount, String currency) {
        if (amount == null || amount.signum() <= 0 || currency == null) return null;
        try {
            int scale = Currency.getInstance(currency).getDefaultFractionDigits();
            if (scale < 0) return null;
            return amount.movePointRight(scale).longValueExact();
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return null;
        }
    }

    public static long target(long granted, long refunded, long original) {
        return BigInteger.valueOf(granted).multiply(BigInteger.valueOf(refunded))
                .divide(BigInteger.valueOf(original)).longValueExact();
    }
}
