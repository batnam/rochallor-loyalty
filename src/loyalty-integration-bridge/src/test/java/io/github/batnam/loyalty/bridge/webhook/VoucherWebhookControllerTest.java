package io.github.batnam.loyalty.bridge.webhook;

import io.github.batnam.loyalty.bridge.config.BridgeTopics;
import io.github.batnam.loyalty.bridge.config.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class VoucherWebhookControllerTest {

    @Test
    void malformedOrUnstorableReferencesNeverReachKafka() throws Exception {
        HmacVerifier verifier = mock();
        when(verifier.verify(anyString(), anyLong(), anyString(), any())).thenReturn(true);
        KafkaTemplate<String, String> kafka = mock();
        var controller = new VoucherWebhookController(verifier, new JacksonConfig().appObjectMapper(), kafka, mock());
        String oversized = "x".repeat(257);
        for (var raw : java.util.List.of("null", "{\"jobHandle\":\"j\"}",
                "{\"jobHandle\":\"" + oversized + "\",\"status\":\"FAILED\"}",
                "{\"jobHandle\":\"j\",\"status\":\"READY\",\"voucherCode\":\"" + oversized + "\"}")) {
            assertThat(controller.receive("sig", 123L, raw).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        verifyNoInteractions(kafka);
    }

    @Test
    void onlyAcceptWebhookAfterBrokerAcknowledgesTheEvent() throws Exception {
        String raw = """
                {"jobHandle":"job-1","status":"READY","voucherCode":"issued"}
                """;
        HmacVerifier verifier = mock();
        when(verifier.verify(eq("sig"), eq(123L), eq(raw), any())).thenReturn(true);
        BridgeTopics topics = mock();
        when(topics.fulfillmentResume()).thenReturn("resume");
        KafkaTemplate<String, String> kafka = mock();
        when(kafka.send(eq("resume"), eq("job-1"), anyString()))
                .thenThrow(new IllegalStateException("producer unavailable"))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")))
                .thenReturn(CompletableFuture.completedFuture(null));
        var controller = new VoucherWebhookController(verifier, new JacksonConfig().appObjectMapper(), kafka, topics);

        assertThat(controller.receive("sig", 123L, raw).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(controller.receive("sig", 123L, raw).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(controller.receive("sig", 123L, raw).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }
}
