package io.github.batnam.loyalty.redemption;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * loyalty-redemption — the two-phase redemption Saga (C4 L3 {@code loyalty-redemption}).
 *
 * <p>Redemption owns the catalogue, order state and inventory. Core owns the reservation.
 * Cashback retries look up the original payment. Linked partner vouchers settle through
 * the Engine worker. Both paths publish outcomes through the transactional outbox.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class RedemptionApplication {
    public static void main(String[] args) {
        SpringApplication.run(RedemptionApplication.class, args);
    }
}
