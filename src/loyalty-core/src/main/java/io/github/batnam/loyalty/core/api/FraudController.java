package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.fraud.FraudAlerts;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class FraudController {
    private final FraudAlerts alerts;

    public FraudController(FraudAlerts alerts) {
        this.alerts = alerts;
    }

    public record Page(List<FraudAlerts.Alert> items, String nextCursor) {}

    @GetMapping("/fraud/alerts")
    public Page list(@RequestParam(required = false) Long programId, @RequestParam(required = false) Long cursor,
                     @RequestParam(defaultValue = "20") int limit) {
        if (limit < 1 || limit > 100) {
            throw CoreException.badRequest("INVALID_LIMIT", "limit must be between 1 and 100");
        }
        var rows = alerts.list(programId, cursor == null ? Long.MAX_VALUE : cursor, limit + 1);
        if (rows.size() <= limit) return new Page(rows, null);
        return new Page(rows.subList(0, limit), Long.toString(rows.get(limit - 1).alertId()));
    }
}
