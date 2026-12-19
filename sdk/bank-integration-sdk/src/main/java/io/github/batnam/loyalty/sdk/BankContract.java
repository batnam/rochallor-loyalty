package io.github.batnam.loyalty.sdk;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.Set;

/** Transport-independent wire types. No account goes into a loyalty event. */
public final class BankContract {
    private BankContract() {}

    public static final class InvalidField extends IllegalArgumentException {
        public InvalidField(String field) { super(field); }
    }

    public record Customer(String source, String externalId) {
        public Customer {
            if (source == null || !source.matches("[A-Z][A-Z0-9_]{0,31}")) throw new InvalidField("source");
            if (externalId == null || externalId.isBlank() || externalId.length() > 128
                    || !externalId.strip().equals(externalId) || externalId.chars().anyMatch(Character::isISOControl)) {
                throw new InvalidField("externalId");
            }
        }
    }

    public record Money(long amountMinor, String currency) {
        public Money {
            if (amountMinor <= 0) throw new InvalidField("amountMinor");
            if (currency == null || !Set.of("USD", "THB", "VND").contains(currency)) throw new InvalidField("currency");
        }

        public static Money fromMajor(String amount, String currency) {
            if (amount == null || !amount.matches("[0-9]{1,19}(\\.[0-9]{1,2})?")) throw new InvalidField("amount");
            try {
                long units = new BigDecimal(amount).movePointRight("VND".equals(currency) ? 0 : 2).longValueExact();
                if (units <= 0) throw new InvalidField("amount");
                return new Money(units, currency);
            } catch (ArithmeticException invalid) {
                throw new InvalidField("amount");
            }
        }
    }

    public record CardSpend(String eventId, String occurredAt, long amountMinor, String currency) {}
    public record Envelope(int schemaVersion, String source, String externalId, String channel, CardSpend event) {}

    public static Optional<Envelope> mapCard(Customer customer, String transactionId, String stage,
                                             String occurredAt, Money money) {
        if (transactionId == null || transactionId.isBlank() || transactionId.length() > 220
                || transactionId.chars().anyMatch(Character::isISOControl)) {
            throw new InvalidField("transactionId");
        }
        if (stage == null) throw new InvalidField("stage");
        try {
            Instant.parse(occurredAt);
        } catch (DateTimeParseException | NullPointerException invalid) {
            throw new InvalidField("occurredAt");
        }
        return switch (stage) {
            case "INITIATED", "AUTHORISED", "CANCELLED" -> Optional.empty();
            case "SETTLED" -> Optional.of(new Envelope(2, customer.source(), customer.externalId(), "card_spend",
                    new CardSpend(transactionId, occurredAt, money.amountMinor(), money.currency())));
            default -> throw new InvalidField("stage");
        };
    }

    public record Payout(String orderId, String source, String externalId, String accountNumber,
                         long amountMinor, String currency) {
        public Payout(String id, Customer customer, String account, Money money) {
            this(id, customer.source(), customer.externalId(), account, money.amountMinor(), money.currency());
        }

        public Payout {
            validateOrder(orderId);
            if (accountNumber == null || accountNumber.isBlank()) throw new InvalidField("accountNumber");
            new Customer(source, externalId);
            new Money(amountMinor, currency);
        }

        @Override public String toString() { return "Payout[orderId=" + orderId + "]"; }
    }

    public static void validateOrder(String orderId) {
        if (orderId == null || !orderId.matches("[A-Za-z0-9_-]{1,128}")) throw new InvalidField("orderId");
    }

    public enum Status { PAID, DECLINED, PENDING }

    public record Receipt(String orderId, Status status, String externalRef) {
        public static Receipt classify(String order, String returnedOrder, String status, String ref) {
            validateOrder(order);
            if (order.equals(returnedOrder)) {
                if ("PAID".equals(status) && ref != null && !ref.isBlank() && ref.length() <= 255) {
                    return new Receipt(order, Status.PAID, ref);
                }
                if ("DECLINED".equals(status) && ref == null) return new Receipt(order, Status.DECLINED, null);
            }
            return new Receipt(order, Status.PENDING, null);
        }
    }

    /** The bank deduplicates by order ID. After any uncertain write the caller must use lookup. */
    public interface PaymentHub {
        Receipt submit(Payout order);
        Receipt lookup(String orderId);
    }
}
