package io.github.batnam.loyalty.redemption.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
public class SchedulingConfig {

    // Workflow HTTP retries must not delay cashback reconciliation or outbox delivery.
    @Bean(defaultCandidate = false)
    @ConditionalOnProperty("redemption.workflow.url")
    public ThreadPoolTaskScheduler voucherScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("voucher-");
        return scheduler;
    }
}
