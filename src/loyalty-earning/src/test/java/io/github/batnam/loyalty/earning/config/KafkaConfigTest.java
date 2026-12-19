package io.github.batnam.loyalty.earning.config;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaConfigTest {
    @Test
    void leaveSessionTimeoutToKafkaUnlessConfiguredByDeployment() {
        var base = new KafkaConfig("localhost:9092", "earning", null);
        var lab = new KafkaConfig("localhost:9092", "earning", 12000);
        assertThat(base.consumerFactory().getConfigurationProperties())
                .doesNotContainKey(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG);
        assertThat(lab.consumerFactory().getConfigurationProperties())
                .containsEntry(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 12000);
    }
}
