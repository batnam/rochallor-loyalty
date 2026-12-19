package io.github.batnam.loyalty.bridge.validate;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

/**
 * Validates an inbound ingress message against its JSON Schema (: JSON Schema on MSK, no
 * registry — the schema is bundled and validated in-process). Loaded once at startup.
 */
@Component
public class IngressSchemaValidator {

    private final Set<String> currencies;
    private final String source;
    private final JsonSchema cardSpendSchema;
    private final JsonSchema paymentSchema;
    private final JsonSchema reversalSchema;
    private final JsonSchema lifecycleSchema;
    private final JsonSchema termDepositSchema;

    public IngressSchemaValidator(@Value("${bank.allowed-currencies:VND,USD}") Set<String> currencies,
                                  @Value("${bank.identity.source:CIF}") String source) throws IOException {
        this.currencies = currencies;
        this.source = source;
        this.cardSpendSchema = load("schema/loyalty.ingress.card_spend.v1.json");
        this.termDepositSchema = load("schema/loyalty.ingress.term_deposit.v1.json");
        this.paymentSchema = load("schema/loyalty.ingress.payment.v1.json");
        this.reversalSchema = load("schema/loyalty.ingress.reversal.v1.json");
        this.lifecycleSchema = load("schema/loyalty.ingress.customer_lifecycle.v1.json");
    }

    private static JsonSchema load(String classpath) throws IOException {
        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        try (InputStream in = new ClassPathResource(classpath).getInputStream()) {
            return factory.getSchema(in);
        }
    }

    private Set<String> validate(JsonSchema schema, JsonNode node) {
        if (node == null || !node.isObject()) return Set.of("invalid envelope");
        if (!"CIF".equals(source) || !node.path("customerId").isIntegralNumber()
                || !node.path("customerId").canConvertToLong() || node.path("customerId").longValue() < 0) {
            return Set.of("invalid customerId");
        }
        var errors = schema.validate(node);
        if (!errors.isEmpty()) return Set.of("invalid field " + errors.iterator().next().getInstanceLocation());
        if (schema != lifecycleSchema && node.hasNonNull("amount")) {
            String code = node.path("currency").asText();
            if (!currencies.contains(code)) return Set.of("unsupported currency");
            // Core owns the durable refusal and replay key for a malformed refund amount.
            if (schema == reversalSchema) return Set.of();
            try {
                node.get("amount").decimalValue().movePointRight("VND".equals(code) ? 0 : 2).longValueExact();
            } catch (ArithmeticException invalid) {
                return Set.of("invalid amount precision or range");
            }
        }
        return Set.of();
    }

    /** @return empty set when valid; otherwise the validation failures. */
    public Set<String> validateCardSpend(JsonNode node) {
        return validate(cardSpendSchema, node);
    }

    public Set<String> validatePayment(JsonNode node) {
        return validate(paymentSchema, node);
    }

    public Set<String> validateReversal(JsonNode node) {
        return validate(reversalSchema, node);
    }

    public Set<String> validateLifecycle(JsonNode node) {
        return validate(lifecycleSchema, node);
    }

    public Set<String> validateTermDeposit(JsonNode node) {
        return validate(termDepositSchema, node);
    }
}
