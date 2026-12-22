package io.github.batnam.loyalty.core.consume;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.core.member.MembershipAggregate;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;

/**
 * Consumes {@code loyalty.member.lifecycle.v1} produced by {@code loyalty-integration-bridge} and
 * drives the Member State Machine (L3 §3.3). v1 contract carries one {@code lifecycleType}:
 * {@code CUSTOMER_CLOSED} → close every Member the Customer holds. Keyed on {@code customerId}
 * (a Member may not exist for an unenrolled Customer — that close is a silent no-op).
 */
@Component
public class MemberLifecycleConsumer {

    private static final Logger log = LoggerFactory.getLogger(MemberLifecycleConsumer.class);

    private final ObjectMapper mapper;
    private final MembershipAggregate membership;
    private final JdbcTemplate db;

    public MemberLifecycleConsumer(ObjectMapper mapper, MembershipAggregate membership, JdbcTemplate db) {
        this.mapper = mapper;
        this.membership = membership;
        this.db = db;
    }

    @KafkaListener(topics = "${core.topics.member-lifecycle}")
    @Transactional
    public void onLifecycle(ConsumerRecord<String, String> record) throws Exception {
        JsonNode node = mapper.readTree(record.value());
        String lifecycleType = node.path("lifecycleType").asText();
        long customerId = node.path("customerId").asLong();

        if ("CUSTOMER_CLOSED".equals(lifecycleType)) {
            String id = node.path("eventId").textValue();
            if (id == null || id.isBlank() || !node.path("customerId").isIntegralNumber()
                    || !node.path("customerId").canConvertToLong()) throw new IllegalArgumentException("invalid closure");
            Instant at = node.hasNonNull("occurredAt") ? Instant.parse(node.get("occurredAt").asText()) : null;
            Timestamp time = at == null ? null : Timestamp.from(at);
            int saved = db.update("""
                    insert into member_closure_receipt(event_id,customer_id,occurred_at)
                    values (?,?,?) on conflict do nothing
                    """, id, customerId, time);
            if (saved == 0) {
                if (!Boolean.TRUE.equals(db.queryForObject("""
                        select customer_id=? and occurred_at is not distinct from ? from member_closure_receipt
                         where event_id=?
                        """, Boolean.class, customerId, time, id)))
                    throw new IllegalArgumentException("closure event ID reused with different content");
                return;
            }
            membership.closeForCustomer(customerId, "CUSTOMER_CLOSED", at);
        } else {
            log.warn("ignoring unsupported lifecycleType={} (customerId={})", lifecycleType, customerId);
        }
    }
}
