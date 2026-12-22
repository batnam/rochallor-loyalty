package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.consume.EarnEvent;
import io.github.batnam.loyalty.earning.error.EarningException;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Service
public class PolicyFacts {
    public record Observation(Long customerId, Instant observedAt, Map<String, Object> fields,
                              String reference, Map<String,String> units) {}
    private record Snapshot(String value, String observedAt, String reference) {}
    public record Evidence(String source, String field, String unit, String observedAt, String reference) {}

    private final PolicySettings settings;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    public PolicyFacts(PolicySettings settings, JdbcTemplate db, ObjectMapper mapper) {
        this.settings = settings;
        this.db = db;
        this.mapper = mapper;
    }

    /** Raw events carry neither membership history nor trusted observation or module evidence. */
    static Map<String,Object> eventFacts(Map<String,Object> payload, ZonedDateTime at) {
        var values = new HashMap<>(payload);
        values.keySet().removeIf(key -> key.startsWith("_source."));
        values.remove("_module.evidence");
        values.remove("moduleGroup");
        values.remove("tier");
        values.remove("multiplier");
        values.remove("membershipHours");
        values.put("hour", at.getHour());
        values.put("dayOfWeek", at.getDayOfWeek().getValue());
        return values;
    }

    public void accept(long program, String name, String key, Observation data) {
        var source = settings.sources().get(name);
        if (source == null || key == null || !source.programs().contains(program)
                || !MessageDigest.isEqual(source.serviceKey().getBytes(StandardCharsets.UTF_8),
                                          key.getBytes(StandardCharsets.UTF_8)))
            throw new EarningException(HttpStatus.FORBIDDEN, "SOURCE_FORBIDDEN", "unauthorized feed");
        if (data == null || data.customerId() == null || data.observedAt() == null || data.observedAt().isAfter(Instant.now())
                || data.fields() == null || data.fields().isEmpty() || !source.fields().keySet().containsAll(data.fields().keySet()))
            throw new IllegalArgumentException("invalid observation");
        if (source.requireReference() && (data.reference() == null || data.units() == null)
                || data.reference() != null && !data.reference().matches("[A-Za-z0-9_-]{1,64}")
                || data.units() != null && !data.fields().keySet().containsAll(data.units().keySet()))
            throw new IllegalArgumentException("invalid observation reference or units");
        data.fields().forEach((field, value) -> {
            if (data.units() != null && !java.util.Objects.equals(data.units().get(field), source.units().get(field)))
                throw new IllegalArgumentException("invalid observation unit");
            if (!validValue(source.fields().get(field), value)) throw new IllegalArgumentException("invalid field type");
        });
        try {
            int saved = db.update("""
                    insert into policy_fact(program_id,customer_id,source,observed_at,fields,units,source_ref) values (?,?,?,?,?::jsonb,?::jsonb,?)
                    on conflict(program_id,customer_id,source,observed_at)
                    do update set fields=excluded.fields where policy_fact.fields=excluded.fields and policy_fact.units=excluded.units
                      and policy_fact.source_ref is not distinct from excluded.source_ref
                    """, program, data.customerId(), name, Timestamp.from(data.observedAt()),
                    mapper.writeValueAsString(data.fields()), mapper.writeValueAsString(source.units()), data.reference());
            if (saved == 0) throw EarningException.conflict("FACT_CONFLICT", "observation already recorded");
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("invalid observation", ex);
        }
    }

    private static boolean validValue(Expression.Type type, Object value) {
        return switch (type) {
            case NUMBER -> value instanceof Number;
            case BOOLEAN -> value instanceof Boolean;
            case TEXT -> value instanceof String s && s.length() <= 2048;
        };
    }

    private PolicySettings.Source authorizedSource(long program, Policy.Fact fact) {
        var source = settings.sources().get(fact.source());
        return source != null && source.programs().contains(program) && source.matches(fact) ? source : null;
    }

    private Snapshot snapshot(long program, long customer, Instant at, Policy.Fact fact, PolicySettings.Source source) {
        String jsonType = switch (fact.type()) {
            case NUMBER -> "number";
            case BOOLEAN -> "boolean";
            case TEXT -> "string";
        };
        return db.query("""
                select (fields -> ?)::text, observed_at, source_ref from policy_fact
                 where program_id=? and customer_id=? and source=? and observed_at between ? and ?
                   and (units ->> ?) is not distinct from cast(? as text) and jsonb_typeof(fields -> ?) = ?
                   and (not ? or source_ref is not null)
                 order by observed_at desc limit 1
                """, rs -> rs.next() ? new Snapshot(rs.getString(1), rs.getTimestamp(2).toInstant().toString(),
                rs.getString(3)) : null, fact.field(), program, customer, fact.source(),
                Timestamp.from(at.minusSeconds(fact.maxAgeSeconds())), Timestamp.from(at),
                fact.field(), fact.unit(), fact.field(), jsonType, source.requireReference());
    }

    /** Fetch outside the usage transaction. A failed connector leaves the affected group UNKNOWN. */
    public void prefetch(long program, EarnEvent event, Policy policy) {
        var fetched = new HashSet<String>();
        for (var fact : policy.facts()) {
            if (fact.source() == null) continue;
            var source = authorizedSource(program, fact);
            if (source == null || source.url() == null
                    || snapshot(program, event.customerId(), event.occurredAt(), fact, source) != null
                    || !fetched.add(fact.source())) continue;
            var factory = new SimpleClientHttpRequestFactory();
            int timeout = source.timeoutMillis() == null ? 1500 : source.timeoutMillis();
            factory.setConnectTimeout(timeout);
            factory.setReadTimeout(timeout);
            try {
                var observation = RestClient.builder().requestFactory(factory).build().get()
                        .uri(source.url() + "?programId={p}&customerId={c}&at={at}", program, event.customerId(), event.occurredAt())
                        .header("X-Service-Key", source.serviceKey()).retrieve().body(Observation.class);
                if (observation != null && observation.customerId() != null && observation.observedAt() != null && observation.customerId().equals(event.customerId())
                        && !observation.observedAt().isAfter(event.occurredAt()))
                    accept(program, fact.source(), source.serviceKey(), observation);
            } catch (RestClientException | IllegalArgumentException | EarningException unavailable) {
                // The durable source retry will ask for the original as-of timestamp again.
            }
        }
    }

    /** Only a saved decision can supply original definitions. Raw event fields are never observations. */
    void resolve(long program, long customer, Instant at, Policy policy, List<Policy.Fact> original,
                 Map<String,Object> values) {
        for (var fact : policy.facts()) {
            if (fact.source() == null) continue;
            var source = authorizedSource(program, fact);
            String key = "_source." + fact.name();
            boolean referenced = values.get(key) instanceof Map<?,?> evidence && evidence.get("reference") != null;
            if (source != null && original.contains(fact) && validValue(fact.type(), values.get(fact.name()))
                    && (!source.requireReference() || referenced)) continue;

            values.remove(fact.name());
            values.remove(key);
            if (source == null) continue;
            var value = snapshot(program, customer, at, fact, source);
            if (value != null) {
                try {
                    values.put(fact.name(), mapper.readValue(value.value(), Object.class));
                    values.put(key, new Evidence(fact.source(),fact.field(),fact.unit(),
                            value.observedAt(),value.reference()));
                } catch (JsonProcessingException ex) {
                    throw new IllegalStateException("invalid saved observation", ex);
                }
            }
        }
    }
}
