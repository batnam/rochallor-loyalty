package io.github.batnam.loyalty.earning.source;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.batnam.loyalty.earning.policy.Policy;

public final class PolicyCodec {
    private static final JsonMapper STRICT = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private PolicyCodec() {}

    public static void checkLocks(Policy policy, java.util.Map<String, String> locks) {
        com.fasterxml.jackson.databind.JsonNode canonical = STRICT.valueToTree(policy);
        locks.forEach((field, expected) -> {
            var actual = canonical.at("/" + field.replace('.', '/'));
            if (!actual.isValueNode() || !actual.asText().equals(expected))
                throw new IllegalArgumentException("locked policy field: " + field);
        });
    }

    public static boolean isPolicy(String json) {
        return tree(json).path("dslVersion").asInt() == 2;
    }

    public static com.fasterxml.jackson.databind.JsonNode tree(String json) {
        try {
            return STRICT.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("invalid stored rule", ex);
        }
    }

    public static Policy read(String json) {
        try {
            var spec = STRICT.readValue(json, Policy.class);
            if (spec == null) throw new IllegalArgumentException("policy required");
            return spec;
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException(ex.getOriginalMessage(), ex);
        } catch (NullPointerException ex) {
            throw new IllegalArgumentException("null policy element", ex);
        }
    }
}
