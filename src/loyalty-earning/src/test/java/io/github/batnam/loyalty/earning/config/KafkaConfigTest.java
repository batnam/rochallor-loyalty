package io.github.batnam.loyalty.earning.config;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KafkaConfigTest {
    @Test
    void clientCertificateSettingsApplyToBothDirectionsWithoutChangingDelivery(@TempDir Path dir) throws IOException {
        var config = new KafkaConfig("broker:9094", "earning", 6000, 1500);
        var file = dir.resolve("client.properties");
        Files.writeString(file, """
                security.protocol=SSL
                ssl.endpoint.identification.algorithm=https
                ssl.keystore.location=/cert/client.p12
                ssl.keystore.type=PKCS12
                group.id=unwanted
                acks=0
                """);
        config.clientSettings(file.toString());
        assertThat(config.kafkaTemplate().getProducerFactory().getConfigurationProperties())
                .containsEntry("security.protocol", "SSL").containsEntry("acks", "all");
        assertThat(config.consumerFactory().getConfigurationProperties())
                .containsEntry("ssl.keystore.location", "/cert/client.p12").containsEntry("group.id", "earning");
        Files.writeString(file, "security.protocol=PLAINTEXT");
        assertThatThrownBy(() -> config.clientSettings(file.toString())).isInstanceOf(IllegalArgumentException.class);
        Files.writeString(file, "security.protocol=SSL\nssl.endpoint.identification.algorithm=");
        assertThatThrownBy(() -> config.clientSettings(file.toString())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void leaveSessionTimeoutToKafkaUnlessConfiguredByDeployment() {
        var base = new KafkaConfig("localhost:9092", "earning", null, null);
        var lab = new KafkaConfig("localhost:9092", "earning", 12000, null);
        assertThat(base.consumerFactory().getConfigurationProperties())
                .doesNotContainKeys(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG);
        assertThat(lab.consumerFactory().getConfigurationProperties())
                .containsEntry(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 12000)
                .doesNotContainKey(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG);
    }

    @Test
    void rejectInvalidSessionAndHeartbeatBeforeStartingConsumers() {
        assertThatThrownBy(() -> new KafkaConfig("localhost:9092", "earning", 0, null))
                .hasMessageContaining("session-timeout-ms");
        for (int invalid : new int[]{0, -1, 6000, 7000}) {
            assertThatThrownBy(() -> new KafkaConfig("localhost:9092", "earning", 6000, invalid))
                    .hasMessageContaining("heartbeat-interval-ms");
        }
    }
}
