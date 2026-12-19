package io.github.batnam.loyalty.earning.api;

import io.github.batnam.loyalty.earning.error.EarningException;
import io.github.batnam.loyalty.earning.policy.BankModules;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/programs/{programId}/modules")
public class ModuleController {
    private final BankModules modules;

    public ModuleController(BankModules modules) {
        this.modules = modules;
    }

    @GetMapping("/catalog")
    public Object catalog(@PathVariable long programId, @RequestHeader("X-Service-Key") String key) {
        modules.authorize(key);
        return modules.catalog(programId);
    }

    @GetMapping
    public Object inspect(@PathVariable long programId, @RequestHeader("X-Service-Key") String key) {
        modules.authorize(key);
        return modules.inspect(programId);
    }

    @PostMapping
    public Object register(@PathVariable long programId, @RequestHeader("X-Service-Key") String key,
                           @RequestHeader("X-Actor-Id") String actor, @RequestBody Object body) {
        modules.authorize(key);
        try {
            return modules.register(programId, actor, body);
        } catch (EarningException failure) {
            modules.blocked(programId, actor, "SUBMIT", null, failure.code());
            throw failure;
        }
    }

    @PostMapping("/{action}")
    public Object review(@PathVariable long programId, @RequestHeader("X-Service-Key") String key,
                         @RequestHeader("X-Actor-Id") String actor, @PathVariable BankModules.Action action,
                         @RequestBody BankModules.Review body) {
        modules.authorize(key);
        try {
            return modules.review(programId, actor, action, body);
        } catch (EarningException failure) {
            modules.blocked(programId, actor, action.name(), body.digest(), failure.code());
            throw failure;
        }
    }
}
