package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.cohort.CohortRepository;
import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.ledger.LedgerRepository;
import io.github.batnam.loyalty.core.ledger.LedgerRepository.HistoryItem;
import org.springframework.data.domain.Limit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/members/{memberId}/programs/{programId}")
public class HistoryController {
    private final LedgerRepository ledger;
    private final CohortRepository cohorts;

    public HistoryController(LedgerRepository ledger, CohortRepository cohorts) {
        this.ledger = ledger;
        this.cohorts = cohorts;
    }

    public record LedgerPage(List<HistoryItem> items, String nextCursor) {}
    public record ExpiringCohort(long amount, Instant expiresAt) {}

    @GetMapping("/ledger")
    public LedgerPage history(@PathVariable long memberId, @PathVariable long programId,
                              @RequestParam(required = false) Long cursor,
                              @RequestParam(defaultValue = "20") int limit) {
        if (limit < 1 || limit > 100) {
            throw CoreException.badRequest("INVALID_LIMIT", "limit must be between 1 and 100");
        }
        var entries = ledger.history(memberId, programId, cursor == null ? Long.MAX_VALUE : cursor,
                Limit.of(limit + 1));
        if (entries.size() <= limit) return new LedgerPage(entries, null);
        return new LedgerPage(entries.subList(0, limit), entries.get(limit - 1).entryId().toString());
    }

    @GetMapping("/expiring-points")
    public List<ExpiringCohort> expiring(@PathVariable long memberId, @PathVariable long programId) {
        return cohorts.findByMemberIdAndProgramIdAndExpiresAtAfterOrderByExpiresAtAsc(
                        memberId, programId, Instant.now()).stream()
                .filter(cohort -> cohort.remaining() > 0)
                .map(cohort -> new ExpiringCohort(cohort.remaining(), cohort.getExpiresAt())).toList();
    }
}
