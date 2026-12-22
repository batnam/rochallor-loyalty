package io.github.batnam.loyalty.earning.config;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.Utils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Explicit Kafka wiring (producer template used by the Outbox Relay + consumer/listener factory for
 * the Earn Event Consumer). Declared explicitly — same rationale as core/bridge — String key/value
 * throughout; earning (de)serialises canonical events to JSON itself. Idempotent producer.
 */
@Configuration
@EnableKafka
public class KafkaConfig {

    private final String bootstrapServers;
    private Map<String, Object> tls = Map.of();
    private final String groupId;
    private final Integer sessionTimeoutMs;
    private final Integer heartbeatIntervalMs;

    public KafkaConfig(@Value("${spring.kafka.bootstrap-servers}") String bootstrapServers,
                       @Value("${spring.application.name}") String groupId,
                       @Value("${earning.session-timeout-ms:#{null}}") Integer sessionTimeoutMs,
                       @Value("${earning.heartbeat-interval-ms:#{null}}") Integer heartbeatIntervalMs) {
        if (sessionTimeoutMs != null && sessionTimeoutMs <= 0)
            throw new IllegalArgumentException("earning.session-timeout-ms must be positive");
        if (heartbeatIntervalMs != null && (heartbeatIntervalMs <= 0 || sessionTimeoutMs == null
                || heartbeatIntervalMs >= sessionTimeoutMs))
            throw new IllegalArgumentException("earning.heartbeat-interval-ms must be positive and below earning.session-timeout-ms");
        this.heartbeatIntervalMs = heartbeatIntervalMs;
        this.bootstrapServers = bootstrapServers;
        this.groupId = groupId;
        this.sessionTimeoutMs = sessionTimeoutMs;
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

    @Bean
    public ConsumerFactory<String, String> consumerFactory() {
        Map<String, Object> props = new HashMap<>(tls);
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        if (sessionTimeoutMs != null) {
            props.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, sessionTimeoutMs);
        }
        if (heartbeatIntervalMs != null) {
            props.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, heartbeatIntervalMs);
        }
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory());
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        return factory;
    }
}
