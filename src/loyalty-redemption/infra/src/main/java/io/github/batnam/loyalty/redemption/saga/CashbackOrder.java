package io.github.batnam.loyalty.redemption.saga;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;

import java.time.Instant;
import java.util.UUID;

/** Immutable payout inputs plus the evidence needed to finish a protected Core reservation. */
@Embeddable
public class CashbackOrder {
    @Column(name = "order_id", updatable = false)
    private UUID orderId;
    @Column(name = "customer_id", updatable = false)
    private Long customerId;
    @Column(name = "account_tag", updatable = false)
    private String accountTag;
    @Column(name = "reward_revision", updatable = false)
    private Integer rewardRevision;
    @Column(name = "payout_amount", updatable = false)
    private Long amount;
    @Column(name = "payout_currency", updatable = false)
    private String currency;

    @Column(name = "payout_in_minor_units", updatable = false)
    private Boolean minorUnits;

    public enum Decision { PAID, DECLINED, CANCELLED }

    @Enumerated(EnumType.STRING)
    @Column(name = "payout_decision")
    private Decision decision;
    @Column(name = "payment_ref")
    private String paymentRef;
    @Column(name = "check_count")
    private Integer checkCount;
    @Column(name = "next_check")
    private Instant nextCheck;

    protected CashbackOrder() {}

    public CashbackOrder(long customerId, String accountTag, int revision, long amount,
                         String currency, boolean minorUnits, Instant nextCheck) {
        this.minorUnits = minorUnits;
        this.orderId = UUID.randomUUID();
        this.customerId = customerId;
        this.accountTag = accountTag;
        this.rewardRevision = revision;
        this.amount = amount;
        this.currency = currency;
        this.checkCount = 0;
        this.nextCheck = nextCheck;
    }

    public boolean matches(long customerId, String accountTag) {
        return this.customerId == customerId && this.accountTag.equals(accountTag);
    }

    public void recordDecision(Decision decision, String ref) {
        this.paymentRef = ref;
        this.decision = decision;
    }

    public void startCheck(Instant next) {
        checkCount++;
        nextCheck = next;
    }

    public void stopChecks() { nextCheck = null; }
    public String id() { return orderId.toString(); }
    public long customerId() { return customerId; }
    public long amount() { return amount; }
    public boolean inMinorUnits() { return Boolean.TRUE.equals(minorUnits); }
    public String currency() { return currency; }
    public Decision decision() { return decision; }
    public String paymentRef() { return paymentRef; }
    public int checkCount() { return checkCount; }
    public Instant nextCheck() { return nextCheck; }
}
