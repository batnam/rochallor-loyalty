package io.github.batnam.loyalty.bridge;

import io.github.batnam.loyalty.bridge.config.JacksonConfig;
import io.github.batnam.loyalty.bridge.validate.IngressSchemaValidator;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IngressBoundaryTest {
    @Test
    void legacyPaymentsMustBeRepresentableInMinorUnits() throws Exception {
        var validator = new IngressSchemaValidator(java.util.Set.of("VND", "USD"), "CIF");
        var mapper = new JacksonConfig().appObjectMapper();
        var event = mapper.createObjectNode().put("eventId", "stable").put("paymentType", "TOPUP")
                .put("occurredAt", "2026-01-01T00:00:00Z").put("schemaVersion", 1)
                .put("customerId", 1).put("amount", 1).put("currency", "VND");
        assertThat(validator.validatePayment(event)).isEmpty();
        assertThat(validator.validatePayment(event.put("amount", 1.5))).isNotEmpty();
        assertThat(validator.validatePayment(event.put("currency", "USD").put("amount", 12.345))).isNotEmpty();
        assertThat(validator.validatePayment(event.put("amount", Long.MAX_VALUE))).isNotEmpty();
        assertThat(validator.validatePayment(event.put("amount", 12.34))).isEmpty();
        assertThat(validator.validatePayment(event.put("customerId", -1))).isNotEmpty();
    }
}
