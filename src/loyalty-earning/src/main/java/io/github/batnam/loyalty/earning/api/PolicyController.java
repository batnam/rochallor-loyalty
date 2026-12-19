package io.github.batnam.loyalty.earning.api;

import io.github.batnam.loyalty.earning.policy.PolicyPreview;
import io.github.batnam.loyalty.earning.config.EarningProperties;
import io.github.batnam.loyalty.earning.source.EarnSourceRegistry;
import io.github.batnam.loyalty.earning.policy.PolicyFacts;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/programs/{programId}/policies")
public class PolicyController {
    private final PolicyPreview preview;

    private final PolicyFacts facts;

    private final EarnSourceRegistry registry;

    private final EarningProperties.Recovery recovery;

    public PolicyController(PolicyPreview preview, PolicyFacts facts, EarnSourceRegistry registry, EarningProperties props) {
        this.recovery = props.recovery();
        this.registry = registry;
        this.facts = facts;
        this.preview = preview;
    }

    @GetMapping("/pending")
    public PolicyPreview.Queue pending(@PathVariable long programId) {
        return preview.queue(programId, recovery);
    }

    @GetMapping("/limit-changes")
    public java.util.List<EarnSourceRegistry.LimitChange> limits(@PathVariable long programId) {
        return registry.limitChanges(programId);
    }

    @PostMapping("/facts/{source}")
    public void accept(@PathVariable long programId, @PathVariable String source,
                       @RequestHeader(value = "X-Service-Key", required = false) String key,
                       @RequestBody PolicyFacts.Observation observation) {
        facts.accept(programId, source, key, observation);
    }

    @GetMapping("/decisions")
    public PolicyPreview.Decision decision(@PathVariable long programId, @RequestParam String eventId) {
        return preview.decision(programId, eventId);
    }

    @PostMapping("/simulate")
    public PolicyPreview.Report simulate(@PathVariable long programId, @RequestBody PolicyPreview.Request request) {
        return preview.simulate(programId, request);
    }
}
