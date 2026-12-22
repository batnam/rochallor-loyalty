package io.github.batnam.loyalty.bridge.velocity;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.bridge.canonical.EarnEvent;
import io.github.batnam.loyalty.bridge.canonical.FraudAlert;
import io.github.batnam.loyalty.bridge.config.BridgeTopics;
import io.github.batnam.loyalty.bridge.config.VelocityProperties;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Cross-cutting fraud detector. Tails the Bridge's own
 * {@code loyalty.earn.translated.v1} output (its own consumer group) and raises an
 * {@code EARN_VELOCITY_SPIKE} on {@code loyalty.fraud.alert.v1} when a customer's earn count within
 * the sliding window crosses the configured threshold. Hysteresis: one alert per crossing, reset
 * when the count falls back below the threshold — avoids per-event alert floods.
 *
 * <p>Degraded-availability: on cold start the in-memory window is rebuilt by replaying the earn
 * stream; during rebuild, alerts may lag. The hot earn/ledger path is unaffected.
 */
@Component
public class VelocityAnomalyConsumer {

    private static final Logger log = LoggerFactory.getLogger(VelocityAnomalyConsumer.class);
    private static final String ANOMALY_TYPE = "EARN_VELOCITY_SPIKE";
    private static final String EVENT_TYPE = "loyalty.fraud.alert.v1";
    private static final String[] PROPAGATED_HEADERS = {"traceparent", "source"};

    private final VelocityProperties cfg;
    private final VelocityPartitions partitions;
    private final ObjectMapper mapper;
    private final KafkaTemplate<String, String> kafka;
    private final BridgeTopics topics;

    public VelocityAnomalyConsumer(VelocityProperties cfg,
                                   VelocityPartitions partitions,
                                   ObjectMapper mapper,
                                   KafkaTemplate<String, String> kafka,
                                   BridgeTopics topics) {
        this.cfg = cfg;
        this.partitions = partitions;
        this.mapper = mapper;
        this.kafka = kafka;
        this.topics = topics;
    }

    @KafkaListener(id = "velocity", containerFactory = "velocityListenerFactory",
            topics = "${bridge.topics.earn-translated}",
            groupId = "${spring.application.name}-velocity")
    public void onEarn(ConsumerRecord<String, String> record, Acknowledgment ack) throws Exception {
        if (!cfg.enabled()) {
            ack.acknowledge();
            return;
        }
        var partition = partitions.get(new TopicPartition(record.topic(), record.partition()));
        boolean replay = record.offset() < partition.resumeOffset();
        EarnEvent earn = mapper.readValue(record.value(), EarnEvent.class);
        if (earn.customerId() != null && earn.eventId() != null && !earn.eventId().isBlank() && earn.occurredAt() != null) {
            Instant now = Instant.now();
            int count = partition.window().recordAndCount(earn.customerId(), earn.eventId(), earn.occurredAt(),
                    Duration.ofDays(cfg.windowDays()), now);
            if (!replay && count == cfg.maxEarnsPerWindow() + 1) {
                try {
                    emitAlert(earn, count, now, record);
                } catch (Exception failure) {
                    partition.window().undo(earn.customerId(), earn.eventId(), earn.occurredAt());
                    throw failure;
                }
            }
        }
        if (!replay) ack.acknowledge();
    }

    private void emitAlert(EarnEvent earn, int count, Instant now, ConsumerRecord<String, String> trigger)
            throws Exception {
        long customerId = earn.customerId();
        FraudAlert alert = new FraudAlert(
                "velocity-spike:" + customerId + ":" + earn.eventId(),
                EVENT_TYPE,
                now,
                1,
                customerId,
                ANOMALY_TYPE,
                cfg.windowDays(),
                (double) count,
                (double) cfg.maxEarnsPerWindow(),
                now);

        ProducerRecord<String, String> out = new ProducerRecord<>(
                topics.fraudAlert(),
                String.valueOf(customerId),
                mapper.writeValueAsString(alert));
        for (String name : PROPAGATED_HEADERS) {
            Header h = trigger.headers().lastHeader(name);
            if (h != null) {
                out.headers().add(name, h.value());
            }
        }
        kafka.send(out).join();
        log.warn("EARN_VELOCITY_SPIKE customerId={} count={} > threshold={} over {}d",
                customerId, count, cfg.maxEarnsPerWindow(), cfg.windowDays());
    }
}
