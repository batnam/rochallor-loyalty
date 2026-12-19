package io.github.batnam.loyalty.redemption.consume;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.redemption.fulfil.PartnerOutcome;
import io.github.batnam.loyalty.redemption.saga.RedemptionOrchestrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Resume Consumer (L3 §3.3) — drains {@code loyalty.fulfillment.resume.v1} and finishes the parked Saga
 * for the partner-dependent 3rd-Party Voucher path. Stateless; it correlates the event's
 * {@code externalRef} to the saga and hands the partner outcome to the Orchestrator, which is idempotent
 * (a late delivery is recorded once without changing the financial outcome).
 */
@Component
public class ResumeConsumer {

    private static final Logger log = LoggerFactory.getLogger(ResumeConsumer.class);

    private final RedemptionOrchestrator orchestrator;
    private final ObjectMapper mapper;

    public ResumeConsumer(RedemptionOrchestrator orchestrator, ObjectMapper appObjectMapper) {
        this.orchestrator = orchestrator;
        this.mapper = appObjectMapper;
    }

    @KafkaListener(topics = "${redemption.topics.ledger-events}")
    public void onLedger(String message) throws Exception {
        var event = mapper.readTree(message);
        if ("ReservationReleased".equals(event.path("eventType").asText())) {
            // Releases have no ledger row. Core puts the reservation id in the envelope's entryId.
            orchestrator.reservationReleased(event.required("entryId").longValue());
        }
    }

    @KafkaListener(topics = "${redemption.topics.fulfillment-resume}",
            containerFactory = "kafkaListenerContainerFactory")
    public void onResume(String message) {
        ResumeEvent event;
        try {
            event = mapper.readValue(message, ResumeEvent.class);
        } catch (Exception e) {
            log.error("unparseable resume event, skipping: {}", message, e);
            return;   // poison message — don't block the partition (DLQ wiring is infra, out of scope)
        }
        log.debug("resume externalRef={} outcome={}", event.externalRef(), event.outcome());
        orchestrator.resume(event.externalRef(),
                new PartnerOutcome(event.isSuccess(), event.externalRef(), event.payload()));
    }
}
