package io.github.batnam.loyalty.earning.api;

import io.github.batnam.loyalty.earning.api.dto.EarningDtos.RuleStatusRequest;
import io.github.batnam.loyalty.earning.policy.FactUpgrades;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
public class FactUpgradeController {
    private final FactUpgrades upgrades;

    public FactUpgradeController(FactUpgrades upgrades) {
        this.upgrades = upgrades;
    }

    @GetMapping("/programs/{programId}/policies/dependencies")
    public List<FactUpgrades.Dependency> list(@PathVariable long programId, @RequestParam String fact,
                                              @RequestParam int version) {
        return upgrades.dependencies(programId, fact, version);
    }

    @PostMapping("/programs/{programId}/policies/upgrades")
    @ResponseStatus(HttpStatus.CREATED)
    public FactUpgrades.Plan propose(@PathVariable long programId, @RequestHeader("X-Actor-Id") String actor,
                                     @RequestBody FactUpgrades.Change change) {
        return upgrades.propose(programId, actor, change);
    }

    @GetMapping("/programs/{programId}/policies/upgrades/{id}")
    public FactUpgrades.Plan read(@PathVariable long programId, @PathVariable long id) {
        return upgrades.get(id, programId);
    }

    @GetMapping("/fact-upgrades/{id}")
    public FactUpgrades.Plan target(@PathVariable long id) {
        return upgrades.get(id, null);
    }

    @PatchMapping("/fact-upgrades/{id}")
    public FactUpgrades.Plan apply(@PathVariable long id, @RequestHeader("X-Actor-Id") String actor,
                                   @RequestBody RuleStatusRequest request) {
        return upgrades.apply(id, actor, request);
    }
}
