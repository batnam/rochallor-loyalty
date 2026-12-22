package io.github.batnam.loyalty.campaign.drawing;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

import java.time.Instant;

/**
 * One Member entry into a Drawing (L3 §5 {@code drawing_entry}). Written by the Entry Service via a single
 * window-gated conditional INSERT (no SELECT-then-INSERT race); {@code idempotencyKey} is UNIQUE so a
 * redemption-Saga replay is a no-op. {@code weight} is frozen at entry time for WEIGHTED selection.
 * Only the settlement and its ledger reference may change, in a single conditional update.
 */
@Entity
@Immutable
@Table(name = "drawing_entry")
public class DrawingEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "entry_id")
    private Long entryId;

    @Column(name = "drawing_id", nullable = false)
    private Long drawingId;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    @Column(name = "saga_id")
    private Long sagaId;

    @Column(name = "idempotency_key", nullable = false)
    private String idempotencyKey;

    @Column(name = "weight", nullable = false)
    private int weight;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "settlement", insertable = false, updatable = false)
    private String settlement;

    @Column(name = "ledger_entry_id", insertable = false, updatable = false)
    private Long ledgerEntryId;

    public String getSettlement() { return settlement; }
    public Long getLedgerEntryId() { return ledgerEntryId; }

    protected DrawingEntry() {
    }

    public Long getEntryId() { return entryId; }
    public Long getDrawingId() { return drawingId; }
    public Long getMemberId() { return memberId; }
    public Long getSagaId() { return sagaId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public int getWeight() { return weight; }
    public Instant getCreatedAt() { return createdAt; }
}
