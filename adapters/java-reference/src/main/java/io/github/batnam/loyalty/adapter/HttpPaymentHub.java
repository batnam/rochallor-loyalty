package io.github.batnam.loyalty.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.sdk.BankContract;
import io.github.batnam.loyalty.sdk.BankContract.PaymentHub;
import io.github.batnam.loyalty.sdk.BankContract.Payout;
import io.github.batnam.loyalty.sdk.BankContract.Receipt;
import io.github.batnam.loyalty.sdk.BankContract.Status;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** A single HTTP attempt. Uncertain writes are resolved by an independent GET with the same ID. */
final class HttpPaymentHub implements PaymentHub {
    private final ObjectMapper mapper;
    private final URI base;
    private final Duration timeout;
    private final HttpClient client;

    HttpPaymentHub(ObjectMapper mapper, URI base, Duration timeout) {
        this.mapper = mapper;
        this.base = base;
        this.timeout = timeout;
        this.client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build();
    }

    @Override
    public Receipt submit(Payout payout) {
        return send(payout.orderId(), payout);
    }

    @Override
    public Receipt lookup(String orderId) {
        BankContract.validateOrder(orderId);
        return send(orderId, null);
    }

    private Receipt send(String order, Payout payout) {
        try {
            var request = payout == null
                    ? HttpRequest.newBuilder(base.resolve("/disbursements/" + order)).GET()
                    : HttpRequest.newBuilder(base.resolve("/v2/disbursements"))
                        .header("Content-Type", "application/json").header("Idempotency-Key", order)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(payout)));
            var result = client.send(request.timeout(timeout).build(), HttpResponse.BodyHandlers.ofByteArray());
            if (result.statusCode() == 200) {
                JsonNode json = mapper.readTree(result.body());
                if (json != null && (!json.hasNonNull("externalRef") || json.path("externalRef").isTextual())) {
                    return Receipt.classify(order, json.path("orderId").textValue(), json.path("status").textValue(),
                            json.path("externalRef").textValue());
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException unavailable) {
            // Never log the request or response body.
        }
        return new Receipt(order, Status.PENDING, null);
    }
}
