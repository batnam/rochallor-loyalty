package io.github.batnam.loyalty.core.config;

import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.core.LockProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * ShedLock {@link LockProvider} backed by the {@code shedlock} table in loyalty-core RDS (L3 §3.3).
 * core runs multi-pod, so every {@code @Scheduled} job (Expiry, TTL Sweeper) is wrapped in
 * {@code @SchedulerLock} — exactly one pod runs each tick; the rest skip. {@code lock_until} lets a
 * crashed pod release by timeout without operator intervention.
 */
@Configuration
public class SchedulingConfig {

    @Bean(defaultCandidate = false)
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty("bank.workflow.key")
    public org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler workflowScheduler() {
        var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("workflow-");
        return scheduler;
    }

    @Bean
    public LockProvider lockProvider(DataSource dataSource) {
        return new JdbcTemplateLockProvider(
                JdbcTemplateLockProvider.Configuration.builder()
                        .withJdbcTemplate(new JdbcTemplate(dataSource))
                        .usingDbTime()   // use Postgres clock, not per-pod clock
                        .build());
    }
}
