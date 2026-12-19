package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.workflow.RuleWorkflows;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/programs/{program}/workflows")
public class WorkflowController {
    private final RuleWorkflows cases;

    public WorkflowController(RuleWorkflows cases) { this.cases = cases; }

    @PutMapping
    public RuleWorkflows.Route configure(@PathVariable long program, @RequestHeader("X-Service-Key") String key,
                                         @RequestHeader("X-Actor-Id") String actor, @RequestBody RuleWorkflows.Route route) {
        cases.authorize(key);
        return cases.configure(program, actor, route);
    }

    @GetMapping("/{requestId}")
    public RuleWorkflows.Case get(@PathVariable long program, @PathVariable long requestId,
                                  @RequestHeader("X-Service-Key") String key) {
        cases.authorize(key);
        return cases.get(program, requestId);
    }
}
