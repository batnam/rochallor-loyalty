package io.github.batnam.loyalty.adminbff.client;

import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.DryRunResult;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.EarnSource;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.EarningRule;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.RuleCreateRequest;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.RuleDryRunRequest;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.RuleStatusRequest;
import io.github.batnam.loyalty.adminbff.error.BffException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/**
 * Anti-Corruption boundary to loyalty-earning: the Earn Source registry and Earning Rule authoring
 * (create DRAFT, dry-run, activate/archive). Activation (→ ACTIVE) is approval-gated upstream — earning
 * enforces the gate; the BFF forwards the {@code X-Actor-Id} for the audit trail.
 */
@Component
public class EarningClient {

    private final RestClient earning;

    public EarningClient(@Qualifier("earningRestClient") RestClient earningRestClient) {
        this.earning = earningRestClient;
    }

    public List<EarnSource> listEarnSources(long programId) {
        return earning.get()
                .uri("/programs/{programId}/earn-sources", programId)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public List<EarningRule> listRules(long programId) {
        return earning.get()
                .uri("/programs/{programId}/rules", programId)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public EarningRule createRule(String actor, long programId, RuleCreateRequest req) {
        return earning.post()
                .uri("/programs/{programId}/rules", programId)
                .header("X-Actor-Id", actor)
                .body(req)
                .retrieve()
                .body(EarningRule.class);
    }

    public DryRunResult dryRun(long programId, long ruleId, RuleDryRunRequest req) {
        String window = req.eventReplayWindow();
        Instant from;
        Instant to;
        try {
            if (window == null) throw new IllegalArgumentException();
            int slash = window.indexOf('/');
            to = slash < 0 ? Instant.now() : Instant.parse(window.substring(slash + 1));
            from = slash < 0 ? to.minus(Duration.parse(window)) : Instant.parse(window.substring(0, slash));
            if (!from.isBefore(to)) throw new IllegalArgumentException();
        } catch (DateTimeParseException | IllegalArgumentException | ArithmeticException ex) {
            throw new BffException(HttpStatus.BAD_REQUEST, "INVALID_WINDOW", "expected a duration or from/to range");
        }
        return earning.post()
                .uri("/programs/{programId}/rules/{ruleId}/dry-run", programId, ruleId)
                .body(Map.of("from", from, "to", to))
                .retrieve()
                .body(DryRunResult.class);
    }

    public EarningRule updateRuleStatus(String actor, long ruleId, RuleStatusRequest req) {
        return earning.patch()
                .uri("/rules/{ruleId}", ruleId)
                .header("X-Actor-Id", actor)
                .body(req)
                .retrieve()
                .body(EarningRule.class);
    }
}
