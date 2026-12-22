package io.github.batnam.loyalty.campaign.api;

import io.github.batnam.loyalty.campaign.api.dto.CampaignDtos.DrawingEntryRequest;
import io.github.batnam.loyalty.campaign.api.dto.CampaignDtos.DrawingEntryResponse;
import io.github.batnam.loyalty.campaign.drawing.DrawingEntryRepository.MemberEntry;
import io.github.batnam.loyalty.campaign.drawing.EntryService;
import io.github.batnam.loyalty.campaign.drawing.EntryService.RecordResult;
import io.github.batnam.loyalty.campaign.error.CampaignException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Entries API (loyalty-campaign.yaml, tag Entries / T-13). Creation and settlement are called by
 * {@code loyalty-redemption}'s SweepstakesAdapter inside a Member's redemption Saga. Idempotent on
 * {@code idempotencyKey} — a fresh entry returns 201, an idempotent replay 200; a closed Drawing or a
 * passed window is a 409 {@code DRAWING_CLOSED}.
 */
@RestController
public class EntryController {

    private final EntryService entries;

    public EntryController(EntryService entries) {
        this.entries = entries;
    }

    @GetMapping("/members/{memberId}/programs/{programId}/drawing-entries")
    public List<MemberEntry> list(@PathVariable long memberId, @PathVariable long programId) {
        return entries.listByMember(memberId, programId);
    }

    @PostMapping("/drawings/{drawingId}/entries")
    public ResponseEntity<DrawingEntryResponse> record(@PathVariable long drawingId,
                                                       @RequestBody DrawingEntryRequest req) {
        if (req.programId() == null || req.memberId() == null || req.sagaId() == null || req.idempotencyKey() == null || req.idempotencyKey().isBlank()) {
            throw CampaignException.badRequest("BAD_ENTRY", "programId, memberId, sagaId and idempotencyKey are required");
        }
        RecordResult result = entries.recordEntry(drawingId, req.programId(), req.memberId(), req.sagaId(),
                req.idempotencyKey(), req.weight());
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(DrawingEntryResponse.from(result.entry()));
    }

    public record Settlement(Long programId, Long memberId, Long sagaId, String idempotencyKey,
                             String status, Long entryId, Long ledgerEntryId) {}

    @PostMapping("/drawings/{drawingId}/entries/settle")
    public ResponseEntity<Void> settle(@PathVariable long drawingId, @RequestBody Settlement req) {
        boolean paid = "COMMITTED".equals(req.status()) && req.entryId() != null && req.entryId() > 0
                && req.ledgerEntryId() != null && req.ledgerEntryId() > 0;
        boolean cancelled = "CANCELLED".equals(req.status()) && req.entryId() == null && req.ledgerEntryId() == null;
        if (req.programId() == null || req.memberId() == null || req.sagaId() == null
                || req.idempotencyKey() == null || req.idempotencyKey().isBlank() || !(paid || cancelled))
            throw CampaignException.badRequest("BAD_SETTLEMENT", "entry settlement evidence is incomplete");
        entries.settle(drawingId, req.programId(), req.memberId(), req.sagaId(), req.idempotencyKey(),
                req.entryId(), req.ledgerEntryId());
        return ResponseEntity.noContent().build();
    }
}
