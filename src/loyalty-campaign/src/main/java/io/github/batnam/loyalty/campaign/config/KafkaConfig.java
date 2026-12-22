package io.github.batnam.loyalty.campaign.config;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.Utils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Kafka producer wiring for the Outbox Relay. campaign is a pure <b>producer</b> (it emits
 * {@code loyalty.campaign.*} but consumes nothing), so only the {@link KafkaTemplate} is declared — no
 * consumer factory or listener container. String key/value throughout; campaign serialises canonical
 * events to JSON itself. Idempotent producer.
 */
@Configuration
public class KafkaConfig {

    private final String bootstrapServers;
    private Map<String, Object> tls = Map.of();

    public KafkaConfig(@Value("${spring.kafka.bootstrap-servers}") String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
    }

    @Value("${KAFKA_COMMAND_CONFIG:#{null}}")
    void clientSettings(String path) throws IOException {
        if (path == null) return;
        var settings = Utils.loadProps(path, List.of("security.protocol", "ssl.endpoint.identification.algorithm",
                "ssl.truststore.type", "ssl.truststore.location", "ssl.truststore.password",
                "ssl.keystore.type", "ssl.keystore.location", "ssl.keystore.password", "ssl.key.password"));
        if (!"SSL".equals(settings.getProperty("security.protocol"))
                || !"https".equalsIgnoreCase(settings.getProperty("ssl.endpoint.identification.algorithm", "https"))
                || settings.getProperty("ssl.keystore.location", "").isBlank()) {
            throw new IllegalArgumentException("Kafka requires SSL, hostname verification and a client keystore");
        }
        tls = Utils.propsToMap(settings);
    }

    @Bean
    public KafkaTemplate<String, String> kafkaTemplate() {
        Map<String, Object> props = new HashMap<>(tls);
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(props));
    }
}
