package io.github.batnam.loyalty.earning.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Externalised config under {@code earning.*} (topic names, default Program, core base-URL, outbox
 * batch, cap-purge cron) so a deployment can override without a rebuild. Mirrors core's
 * {@code CoreProperties} / the bridge's {@code BridgeTopics} approach.
 */
@ConfigurationProperties(prefix = "earning")
public record EarningProperties(
        Topics topics,
        long defaultProgramId,
        Core core,
        Outbox outbox,
        CapPurge capPurge,
        @DefaultValue Recovery recovery
) {
    public record Recovery(@DefaultValue("20") int batchSize, @DefaultValue("60") int retrySeconds,
                           @DefaultValue("500") int warningCount, @DefaultValue("24") int warningHours) {
        public Recovery {
            if (batchSize < 1 || batchSize > 200 || retrySeconds < 5 || retrySeconds > 3600
                    || warningCount < 1 || warningHours < 1 || warningHours > 8760)
                throw new IllegalArgumentException("invalid earning recovery limits");
        }
    }

    public record Topics(
            String earnTranslated,   // consumed (from loyalty-integration-bridge)
            String pointsEarned      // produced
    ) {}

    public record Core(String baseUrl) {}

    public record Outbox(int relayBatchSize) {}

    public record CapPurge(String cron) {}
}
