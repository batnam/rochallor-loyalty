package io.github.batnam.loyalty.campaign.outbox;

import io.github.batnam.loyalty.campaign.config.CampaignProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Limit;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class OutboxRelayTest {
    @Test
    void failedAcknowledgmentKeepsWholeBatchPendingForRetry() {
        OutboxRepository repo = mock();
        KafkaTemplate<String, String> kafka = mock();
        var properties = new CampaignProperties(null, 1, "TEST", null, null, new CampaignProperties.Outbox(2));
        var relay = new OutboxRelay(repo, kafka, null, properties);
        var batch = List.of(OutboxEntry.pending("drawing", "winner", "topic", "1", "first"),
                OutboxEntry.pending("drawing", "winner", "topic", "1", "second"));
        when(repo.findByStatusOrderByCreatedAtAsc(OutboxEntry.Status.PENDING, Limit.of(2))).thenReturn(batch);
        when(kafka.send("topic", "1", "first")).thenReturn(CompletableFuture.completedFuture(null));
        when(kafka.send("topic", "1", "second"))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThatThrownBy(relay::drain).isInstanceOf(CompletionException.class);
        assertThat(batch).extracting(OutboxEntry::getStatus).containsOnly(OutboxEntry.Status.PENDING);
        relay.drain();
        assertThat(batch).extracting(OutboxEntry::getStatus).containsOnly(OutboxEntry.Status.SENT);
        verify(kafka, times(2)).send("topic", "1", "second");
    }
}
