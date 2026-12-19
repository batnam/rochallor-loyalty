package io.github.batnam.loyalty.bridge.translate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import io.github.batnam.loyalty.bridge.config.BridgeTopics;
import io.github.batnam.loyalty.bridge.config.PaymentMapping;
import io.github.batnam.loyalty.bridge.ingress.CardSpendIngress;
import io.github.batnam.loyalty.bridge.ingress.CustomerLifecycleIngress;
import io.github.batnam.loyalty.bridge.ingress.PaymentIngress;
import io.github.batnam.loyalty.bridge.ingress.ReversalIngress;
import io.github.batnam.loyalty.bridge.ingress.TermDepositIngress;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** V2 money is an integer count of minor units. The existing canonical DSL consumes currency units. */
@Component
public class ExternalEventTranslator {
    private static final Map<String, Integer> SCALE = Map.of("VND", 0, "USD", 2, "THB", 2);
    private final Map<String, JsonSchema> validators = new HashMap<>();
    private final Set<String> currencies;
    private final ObjectMapper mapper;
    private final BridgeTopics topics;
    private final PaymentMapping mapping;

    public ExternalEventTranslator(ObjectMapper mapper, BridgeTopics topics, PaymentMapping mapping,
                                   @Value("${bank.allowed-currencies:VND,USD,THB}") Set<String> currencies)
            throws IOException {
        this.mapper = mapper;
        this.topics = topics;
        this.mapping = mapping;
        this.currencies = currencies;
        // Retain the channel-specific constraints on the normalized business fields. The v1
        // schemas and their currency allowlists remain unchanged for direct legacy producers.
        var factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        for (String channel : Set.of("card_spend", "payment", "reversal", "term_deposit", "customer_lifecycle")) {
            var resource = new ClassPathResource("schema/loyalty.ingress." + channel + ".v1.json");
            try (var input = resource.getInputStream()) {
                ObjectNode schema = mapper.readValue(input, ObjectNode.class);
                schema.put("$id", "urn:loyalty:normalized:" + channel + ":v2");
                var fields = schema.path("properties");
                // Only a successful v2 identity lookup may supply a private, negative key.
                ((ObjectNode) fields.path("customerId")).remove("minimum");
                ((ObjectNode) fields.path("schemaVersion")).put("const", 2);
                if (fields.get("currency") instanceof ObjectNode currency) {
                    currency.putArray("enum").add("VND").add("USD").add("THB");
                }
                validators.put(channel, factory.getSchema(schema));
            }
        }
    }

    public record Output(String topic, Object payload) {}

    public Output translate(String channel, ObjectNode event, long customerId) throws JsonProcessingException {
        var validator = validators.get(channel);
        if (validator == null || event.has("amount")) throw new IllegalArgumentException("invalid channel or amount");
        if ("customer_lifecycle".equals(channel)) {
            if (event.has("amountMinor") || event.has("currency")) throw new IllegalArgumentException("unexpected money");
        } else {
            var minor = event.path("amountMinor");
            String code = event.path("currency").asText();
            if (!minor.isIntegralNumber() || !minor.canConvertToLong() || minor.longValue() <= 0
                    || !currencies.contains(code) || !SCALE.containsKey(code)) {
                throw new IllegalArgumentException("invalid minor amount or currency");
            }
            event.put("amount", BigDecimal.valueOf(minor.longValue(), SCALE.get(code)));
            event.remove("amountMinor");
        }
        event.put("customerId", customerId);
        event.put("schemaVersion", 2);
        if (!validator.validate(event).isEmpty()) throw new IllegalArgumentException("invalid channel fields");
        return switch (channel) {
            case "card_spend" -> new Output(topics.earnTranslated(),
                    CardSpendTranslator.translate(mapper.treeToValue(event, CardSpendIngress.class)));
            case "payment" -> new Output(topics.earnTranslated(),
                    PaymentTranslator.translate(mapper.treeToValue(event, PaymentIngress.class), mapping));
            case "term_deposit" -> new Output(topics.earnTranslated(),
                    TermDepositTranslator.translate(mapper.treeToValue(event, TermDepositIngress.class)));
            case "reversal" -> new Output(topics.paymentReversed(),
                    ReversalTranslator.translate(mapper.treeToValue(event, ReversalIngress.class)));
            case "customer_lifecycle" -> new Output(topics.memberLifecycle(),
                    LifecycleTranslator.translate(mapper.treeToValue(event, CustomerLifecycleIngress.class)));
            default -> throw new IllegalArgumentException("unknown channel");
        };
    }
}
