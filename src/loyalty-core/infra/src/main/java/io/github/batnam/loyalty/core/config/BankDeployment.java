package io.github.batnam.loyalty.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.LocalDate;
import java.util.List;

/** The bank namespace, calendar and expected program catalogue supplied to this deployment. */
@ConfigurationProperties(prefix = "bank")
public record BankDeployment(String id, String zone, Identity identity, List<Program> programs) {
    public record Identity(String source, String format) {}
    public record Program(long id, String code, String currency, LocalDate effectiveFrom) {}
}
