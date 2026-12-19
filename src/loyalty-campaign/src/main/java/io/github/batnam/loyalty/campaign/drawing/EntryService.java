package io.github.batnam.loyalty.campaign.drawing;

import io.github.batnam.loyalty.campaign.error.CampaignException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Entry Service (L3 §4 component 4) — the T-13 surface. Records one Member entry into an OPEN Drawing via a
 * single window-gated conditional INSERT (no SELECT-then-INSERT race), idempotent on {@code idempotencyKey}.
 *
 * <p>0 rows affected is disambiguated by looking the key up: an existing entry means an idempotent replay
 * (return it, HTTP 200); none means the Drawing is closed or the window has passed (HTTP 409
 * {@code DRAWING_CLOSED}). A duplicate is a successful no-op — we never fail the calling Saga on a replay.
 */
@Service
public class EntryService {

    private final DrawingRepository drawings;
    private final DrawingEntryRepository entries;

    public EntryService(DrawingRepository drawings, DrawingEntryRepository entries) {
        this.drawings = drawings;
        this.entries = entries;
    }

    /** A recorded entry plus whether this call created it (201) or replayed an existing one (200). */
    public record RecordResult(DrawingEntry entry, boolean created) {
    }

    public List<DrawingEntryRepository.MemberEntry> listByMember(long memberId, long programId) {
        return entries.listByMember(memberId, programId);
    }

    @Transactional
    public RecordResult recordEntry(long drawingId, long memberId, Long sagaId, String idempotencyKey,
                                    Integer weight) {
        var drawing = drawings.findByIdForUpdate(drawingId)
                .orElseThrow(() -> CampaignException.notFound("DRAWING_NOT_FOUND", "drawing " + drawingId));
        int units = weight == null ? 1 : Math.max(1, weight);
        if (entries.findByIdempotencyKey(idempotencyKey).isEmpty()) {
            if (drawing.getEntryBudget() != null && entries.countByDrawingId(drawingId) >= drawing.getEntryBudget())
                throw CampaignException.conflict("ENTRY_BUDGET", "drawing entry budget reached");
            if (drawing.getEntriesPerMember() != null &&
                    entries.countByDrawingIdAndMemberId(drawingId, memberId) >= drawing.getEntriesPerMember())
                throw CampaignException.conflict("MEMBER_ENTRY_LIMIT", "member entry limit reached");
            if (entries.insertIfWindowOpen(drawingId, memberId, sagaId, idempotencyKey, units) == 1)
                return new RecordResult(entries.findByIdempotencyKey(idempotencyKey).orElseThrow(), true);
        }
        var existing = entries.findByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> CampaignException.conflict("DRAWING_CLOSED", "drawing is closed or outside its window"));
        if (existing.getDrawingId() != drawingId || existing.getMemberId() != memberId
                || !java.util.Objects.equals(existing.getSagaId(), sagaId) || existing.getWeight() != units)
            throw CampaignException.conflict("IDEMPOTENCY_CONFLICT", "key belongs to another entry");
        return new RecordResult(existing, false);
    }
}
