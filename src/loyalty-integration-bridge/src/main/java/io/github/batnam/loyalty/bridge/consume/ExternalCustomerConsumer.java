package io.github.batnam.loyalty.bridge.consume;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.batnam.loyalty.bridge.translate.ExternalEventTranslator;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/** Resolve the envelope's bank identity once, then use the existing ingress validators and translators. */
@Component
public class ExternalCustomerConsumer {
    private final ObjectMapper mapper;
    private final KafkaTemplate<String, String> kafka;
    private final RestClient core;
    private final ExternalEventTranslator translator;

    public ExternalCustomerConsumer(ObjectMapper mapper, KafkaTemplate<String, String> kafka,
                                    ExternalEventTranslator translator,
                                    @Value("${CORE_BASE_URL:http://localhost:8081}") String coreUrl) {
        this.mapper = mapper;
        this.kafka = kafka;
        this.translator = translator;
        var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.core = RestClient.builder().baseUrl(coreUrl).requestFactory(factory).build();
    }

    private record Customer(long customerId) {}

    @KafkaListener(topics = "${bridge.topics.external-customer:loyalty.ingress.v2}")
    public void onMessage(ConsumerRecord<String, String> record) throws JsonProcessingException {
        ObjectNode envelope;
        try {
            envelope = mapper.readValue(record.value(), ObjectNode.class);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            reject(record, "INVALID_JSON");
            return;
        }
        if (envelope == null || !envelope.path("schemaVersion").isIntegralNumber()
                || !"2".equals(envelope.path("schemaVersion").asText())
                || !(envelope.get("event") instanceof ObjectNode event)
                || !envelope.path("source").isTextual() || !envelope.path("externalId").isTextual()
                || envelope.has("customerId") || event.has("customerId") || event.has("schemaVersion")
                || event.has("externalId")) {
            reject(record, "INVALID_ENVELOPE");
            return;
        }
        Customer customer;
        try {
            customer = core.post().uri("/v2/customer-identities/lookup")
                    .body(Map.of("source", envelope.get("source").asText(), "externalId", envelope.get("externalId").asText()))
                    .retrieve().body(Customer.class);
        } catch (RestClientException ex) {
            reject(record, "IDENTITY_UNRESOLVED");
            return;
        }
        if (customer == null) {
            reject(record, "IDENTITY_UNRESOLVED");
            return;
        }
        ExternalEventTranslator.Output translated;
        try {
            translated = translator.translate(envelope.path("channel").asText(), event, customer.customerId());
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            reject(record, "INVALID_BUSINESS_FIELDS");
            return;
        }
        var out = new ProducerRecord<>(translated.topic(), Long.toString(customer.customerId()),
                mapper.writeValueAsString(translated.payload()));
        for (var name : new String[]{"source", "traceparent"}) {
            var header = record.headers().lastHeader(name);
            if (header != null) out.headers().add(name, header.value());
        }
        kafka.send(out).join();
    }

    private void reject(ConsumerRecord<String, String> record, String reason) {
        var dlq = new ProducerRecord<>(record.topic() + ".dlq", record.key(), record.value());
        dlq.headers().add("dlq-reason", reason.getBytes(StandardCharsets.UTF_8));
        kafka.send(dlq).join();
    }
}
