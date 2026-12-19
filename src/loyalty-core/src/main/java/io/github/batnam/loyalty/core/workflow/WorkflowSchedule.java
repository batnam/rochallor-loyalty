package io.github.batnam.loyalty.core.workflow;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Keep remote workflow latency off the reservation and expiry scheduler. */
@Component
@ConditionalOnProperty("bank.workflow.key")
public class WorkflowSchedule {
    private final WorkflowRelay relay;

    public WorkflowSchedule(WorkflowRelay relay) {
        this.relay = relay;
    }

    @Scheduled(scheduler = "workflowScheduler", fixedDelayString = "${bank.workflow.interval:PT2S}")
    @SchedulerLock(name = "ruleWorkflowRelay", lockAtMostFor = "PT4M")
    public void tick() {
        relay.tick();
    }
}
