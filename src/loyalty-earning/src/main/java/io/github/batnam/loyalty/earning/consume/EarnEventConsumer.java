package io.github.batnam.loyalty.earning.consume;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.config.EarningProperties;
import io.github.batnam.loyalty.earning.engine.RuleEngine;
import io.github.batnam.loyalty.earning.member.MemberRef;
import io.github.batnam.loyalty.earning.member.MemberResolver;
import io.github.batnam.loyalty.earning.replay.EarnEventLogRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.client.HttpClientErrorException;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.LoggerFactory;

import java.util.List;

/** Keep source ingestion separate from the atomic target snapshot so a failed lookup can retry. */
@Component
public class EarnEventConsumer {

    private final boolean eventTimeTargets;
    private final EarningProperties.Recovery recovery;

    private final ObjectMapper mapper;
    private final EarnEventLogRepository replayStore;
    private final MemberResolver memberResolver;
    private final RuleEngine engine;
    private final long defaultProgramId;

    public EarnEventConsumer(ObjectMapper mapper, EarnEventLogRepository replayStore,
                             MemberResolver memberResolver, RuleEngine engine, EarningProperties props,
                             @Value("${earning.event-time-targets:false}") boolean eventTimeTargets) {
        this.eventTimeTargets = eventTimeTargets;
        this.mapper = mapper;
        this.replayStore = replayStore;
        this.memberResolver = memberResolver;
        this.engine = engine;
        this.recovery = props.recovery();
        this.defaultProgramId = props.defaultProgramId();
    }

    @KafkaListener(topics = "${earning.topics.earn-translated}", containerFactory = "kafkaListenerContainerFactory")
    public void onEarnEvent(String message) throws Exception {
        EarnEvent event = mapper.readValue(message, EarnEvent.class);

        if (eventTimeTargets) {
            // Keep first evaluation and a later retry reconstructed from PostgreSQL at identical precision.
            event = new EarnEvent(event.eventId(), event.eventType(),
                    event.occurredAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS), event.schemaVersion(),
                    event.customerId(), event.source(), event.payload());
        }
        // Replay store: persist the translated event (idempotent on event_id) for dry-run.
        String payload = mapper.writeValueAsString(event.payload());
        replayStore.insertIgnore(event.eventId(), event.source(), event.customerId(), payload, event.occurredAt());
        if (!replayStore.matches(event.eventId(), event.source(), event.customerId(), payload, event.occurredAt())) {
            throw new IllegalArgumentException("source event id reused with different content");
        }
        resolve(event);
    }

    private void resolve(EarnEvent event) {
        if (event.eventId().isBlank() || event.eventId().length() > 256) {
            replayStore.resolve(event.eventId(), "INVALID_EVENT_ID");
            return;
        }
        List<MemberRef> members = List.of();
        if (replayStore.resolution(event.eventId()) == null) {
            try {
                members = eventTimeTargets ? memberResolver.activeAt(event.customerId(), event.occurredAt())
                    : memberResolver.resolve(defaultProgramId, event.customerId()).filter(MemberRef::isActive)
                            .stream().toList();
            } catch (HttpClientErrorException.Conflict gap) {
                if (!gap.getResponseBodyAsString().contains("MEMBERSHIP_HISTORY_UNKNOWN")) throw gap;
                replayStore.resolve(event.eventId(), "MEMBERSHIP_HISTORY_UNKNOWN");
                return;
            }
        }
        engine.processTargets(event, members, eventTimeTargets);
    }

    @Scheduled(fixedDelayString = "${earning.delivery-poll:PT10S}")
    public void retryUnresolved() {
        for (String id : replayStore.claimUnresolved(recovery.batchSize(), recovery.retrySeconds())) {
            try {
                var row = replayStore.findById(id).orElseThrow();
                resolve(new EarnEvent(id, "loyalty.earn.translated.v1", row.getOccurredAt(), 1,
                        row.getCustomerId(), row.getSource(), mapper.readValue(row.getPayload(), new TypeReference<>() {})));
            } catch (Exception error) {
                LoggerFactory.getLogger(EarnEventConsumer.class).warn("Earn source pending cause={}",
                        error.getClass().getSimpleName());
            }
        }
    }
}
