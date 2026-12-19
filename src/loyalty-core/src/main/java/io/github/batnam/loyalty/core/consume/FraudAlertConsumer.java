package io.github.batnam.loyalty.core.consume;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.core.fraud.FraudAlerts;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class FraudAlertConsumer {
    private final FraudAlerts alerts;
    private final ObjectMapper mapper;

    public FraudAlertConsumer(FraudAlerts alerts, ObjectMapper mapper) {
        this.alerts = alerts;
        this.mapper = mapper;
    }

    @KafkaListener(topics = "${core.topics.fraud-alert}")
    public void onAlert(String message) throws Exception {
        alerts.record(mapper.readValue(message, FraudAlerts.Event.class));
    }
}
