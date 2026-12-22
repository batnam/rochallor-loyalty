package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class PolicyTest {
    static final String EXAMPLE = """
        {"dslVersion":2,"earnSource":"CARD_SPEND","window":"MONTH","limit":150,
         "facts":[{"name":"cost","type":"NUMBER","version":1,"expression":"amount / 100"}],
         "groups":{"base":"STACK","offer":"BEST_OF"},
         "benefits":[{"key":"base","group":"base","priority":0,"when":"true","points":"cost","balance":"BOTH"},
                     {"key":"vip","group":"offer","priority":1,"when":"tier == 'GOLD'","points":"200","cap":200,"balance":"REDEEMABLE"},
                     {"key":"other","group":"offer","priority":2,"when":"true","points":"120","balance":"REDEEMABLE"}]}
        """;

    @Test void eventTimeUsesBankZoneAndRawPayloadCannotSupplyMembershipEvidence() {
        var at = Instant.parse("2026-05-30T17:00:00Z").atZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        var facts = PolicyFacts.eventFacts(Map.of("hour", 17, "tier", "GOLD", "membershipHours", 24), at);
        assertThat(facts).containsEntry("hour", 0).containsEntry("dayOfWeek", 7)
                .doesNotContainKeys("tier", "membershipHours", "multiplier");
    }

    @Test void snapshotAffectsActualBestOfWithoutConsumingLosers() throws Exception {
        var policy = new ObjectMapper().readValue(EXAMPLE, Policy.class);
        var facts = Map.of("amount", (Object) 10000, "tier", "GOLD");
        var result = policy.evaluate(facts, Map.of("vip",150L), 0);
        assertThat(result.grants()).isEqualTo(Map.of("base",100L, "other",50L));
        assertThat(result.waiting()).isEmpty();
        assertThat(policy.evaluate(Map.of("amount",10000), Map.of(), 0).grants()).isEmpty();
        assertThat(policy.evaluate(facts, Map.of(), 150).grants()).isEmpty();
    }

    @Test void blockedClassificationRetainsEvidenceButCannotGrantOnRetry() throws Exception {
        var mapper = new ObjectMapper();
        var modules = new BankModules(null, mapper, null, null, "lab", "");
        var ref = new Policy.ModuleRef("merchant", 1, "a".repeat(64));
        var prior = Map.of("id", ref.id(), "version", ref.version(), "digest", ref.digest(),
                "group", "LOCAL", "reason", "PARTNER", "fuel", 6, "elapsedMs", 2);
        var facts = new HashMap<String,Object>();
        facts.put("_module.evidence", prior);
        facts.put("moduleGroup", "LOCAL");
        modules.populate(1, ref, facts);
        assertThat(facts).doesNotContainKey("moduleGroup");
        var stored = mapper.writeValueAsString(facts);
        var evidence = mapper.readTree(stored).path("_module.evidence");
        prior.forEach((key, value) -> assertThat(evidence.path(key).asText()).isEqualTo(value.toString()));
        assertThat(evidence.path("blockedReason").asText()).isEqualTo("MODULE_FORBIDDEN");
        assertThat(evidence.path("review").asBoolean()).isTrue();
        var retry = mapper.readValue(stored, new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {});
        modules.populate(1, ref, retry);
        assertThat(mapper.readTree(mapper.writeValueAsString(retry))).isEqualTo(mapper.readTree(stored));
    }

    @Test void strongerSourceGrantDoesNotReuseAnUnreferencedObservation() throws Exception {
        var policy = new ObjectMapper().readValue("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"base":"STACK"},
                 "facts":[{"name":"rating","type":"NUMBER","version":1,"source":"scores","field":"score","maxAgeSeconds":60}],
                 "benefits":[{"key":"base","group":"base","priority":0,"when":"rating > 0","points":"5","balance":"BOTH"}]}
                """, Policy.class);
        var source = new PolicySettings.Source(Set.of(1L), Map.of("score", Expression.Type.NUMBER),
                "fixture", null, null, Map.of(), true);
        var settings = new PolicySettings(null, null, null, Map.of("scores", source), null);
        var facts = new PolicyFacts(settings, mock(JdbcTemplate.class), new ObjectMapper());
        var raw = new HashMap<String,Object>();
        raw.put("rating", 1);
        raw.put("_source.rating", Map.of("source", "scores"));
        var restored = new HashMap<>(raw);
        facts.resolve(1, 10, Instant.EPOCH, policy, policy.facts(), restored);
        assertThat(restored).isEmpty();
        raw.put("_source.rating", Map.of("source", "scores", "reference", "OLD"));
        restored.putAll(raw);
        facts.resolve(2, 10, Instant.EPOCH, policy, policy.facts(), restored);
        assertThat(restored).isEmpty();
        restored.putAll(raw);
        facts.resolve(1, 10, Instant.EPOCH, policy, policy.facts(), restored);
        assertThat(restored).isEqualTo(raw);
        restored.put("rating", "1");
        facts.resolve(1, 10, Instant.EPOCH, policy, policy.facts(), restored);
        assertThat(restored).isEmpty();
    }
}
