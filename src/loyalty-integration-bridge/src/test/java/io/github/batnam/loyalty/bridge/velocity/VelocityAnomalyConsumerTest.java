package io.github.batnam.loyalty.bridge.velocity;

import io.github.batnam.loyalty.bridge.canonical.EarnEvent;
import io.github.batnam.loyalty.bridge.config.BridgeTopics;
import io.github.batnam.loyalty.bridge.config.JacksonConfig;
import io.github.batnam.loyalty.bridge.config.VelocityProperties;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class VelocityAnomalyConsumerTest {

    @Test
    void replayRebuildsCountsAndFailedSendRetriesWithSameIdBeforeAcknowledgment() throws Exception {
        var cfg = new VelocityProperties(true, 30, 1);
        var mapper = new JacksonConfig().appObjectMapper();
        var tp = new TopicPartition("earns", 0);
        var partitions = mock(VelocityPartitions.class);
        when(partitions.get(tp)).thenReturn(new VelocityPartitions.Partition(1, new SlidingWindowCounterStore()));
        KafkaTemplate<String, String> kafka = mock();
        BridgeTopics topics = mock();
        when(topics.fraudAlert()).thenReturn("alerts");
        var listener = new VelocityAnomalyConsumer(cfg, partitions, mapper, kafka, topics);
        Acknowledgment ack = mock();
        var now = Instant.now();
        String first = mapper.writeValueAsString(new EarnEvent("one", "earn", now, 1, 7L, "TOPUP", Map.of()));
        String next = mapper.writeValueAsString(new EarnEvent("two", "earn", now, 1, 7L, "TOPUP", Map.of()));
        listener.onEarn(new ConsumerRecord<>("earns", 0, 0, "7", first), ack);
        verifyNoInteractions(kafka, ack);

        ArgumentCaptor<ProducerRecord<String, String>> alerts = ArgumentCaptor.captor();
        when(kafka.send(alerts.capture()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")))
                .thenReturn(CompletableFuture.completedFuture(null));
        var crossing = new ConsumerRecord<>("earns", 0, 1, "7", next);
        assertThatThrownBy(() -> listener.onEarn(crossing, ack)).isInstanceOf(CompletionException.class);
        verifyNoInteractions(ack);
        listener.onEarn(crossing, ack);
        listener.onEarn(new ConsumerRecord<>("earns", 0, 2, "7", next), ack);
        verify(ack, times(2)).acknowledge();
        assertThat(alerts.getAllValues()).hasSize(2);
        for (var alert : alerts.getAllValues()) {
            assertThat(mapper.readTree(alert.value()).path("eventId").asText()).isEqualTo("velocity-spike:7:two");
        }
    }
}
