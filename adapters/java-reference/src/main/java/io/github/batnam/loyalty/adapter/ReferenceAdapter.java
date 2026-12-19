package io.github.batnam.loyalty.adapter;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.batnam.loyalty.sdk.BankContract;
import io.github.batnam.loyalty.sdk.BankContract.Customer;
import io.github.batnam.loyalty.sdk.BankContract.InvalidField;
import io.github.batnam.loyalty.sdk.BankContract.Money;
import io.github.batnam.loyalty.sdk.BankContract.PaymentHub;
import io.github.batnam.loyalty.sdk.BankContract.Payout;
import io.github.batnam.loyalty.sdk.BankContract.Receipt;
import io.github.batnam.loyalty.sdk.BankContract.Status;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Loopback test endpoint. The card response is a mapping, not a durable delivery acknowledgement. */
public final class ReferenceAdapter {
    private static final ObjectMapper JSON = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private final JsonNode profile;
    private final PaymentHub bank;

    private ReferenceAdapter(JsonNode profile, URI hub) {
        this.profile = profile;
        var payout = profile.path("payout");
        if (!"lab".equals(profile.path("environment").asText()) || profile.path("version").asInt() != 1) {
            throw new IllegalArgumentException("expected lab profile v1");
        }
        bank = payout.path("enabled").asBoolean() && payout.path("lookup").asBoolean()
                && "sync".equals(payout.path("mode").asText())
                ? new HttpPaymentHub(JSON, hub, Duration.ofSeconds(payout.path("timeoutSeconds").asLong())) : null;
    }

    public static void main(String[] args) throws IOException {
        var adapter = new ReferenceAdapter(JSON.readTree(new File(args[0])), URI.create(args[1]));
        String host = args.length == 4 && "--container".equals(args[3]) ? "0.0.0.0" : "127.0.0.1";
        var server = HttpServer.create(new InetSocketAddress(host, Integer.parseInt(args[2])), 16);
        server.createContext("/", adapter::handle);
        server.start();
        System.out.println("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void handle(HttpExchange request) throws IOException {
        try (request) {
            try {
                route(request);
            } catch (InvalidField invalid) {
                reply(request, 400, Map.of("code", "INVALID_FIELD", "field", invalid.getMessage()));
            } catch (JsonProcessingException invalid) {
                reply(request, 400, Map.of("code", "INVALID_JSON", "field", "body"));
            }
        }
    }

    private void route(HttpExchange request) throws IOException {
        String path = request.getRequestURI().getPath();
        String method = request.getRequestMethod();
        if (method.equals("GET") && path.equals("/capabilities")) {
            reply(request, 200, Map.of("capabilities", bank == null ? List.of("card") : List.of("card", "payout")));
        } else if (method.equals("POST") && path.equals("/map/card")) {
            JsonNode body = read(request);
            var event = BankContract.mapCard(customer(body), body.path("transactionId").textValue(),
                    body.path("stage").textValue(), body.path("occurredAt").textValue(),
                    Money.fromMajor(body.path("amount").textValue(), currency(body)));
            if (event.isEmpty()) request.sendResponseHeaders(204, -1);
            else reply(request, 200, event.get());
        } else if (bank != null && method.equals("POST")
                && (path.equals("/v2/disbursements") || path.equals("/disbursements"))) {
            JsonNode body = read(request);
            String order = body.path("orderId").textValue();
            BankContract.validateOrder(order);
            if (!order.equals(request.getRequestHeaders().getFirst("Idempotency-Key"))) {
                throw new InvalidField("Idempotency-Key");
            }
            boolean legacy = path.equals("/disbursements");
            String code = currency(body);
            Customer customer;
            if (legacy) {
                JsonNode cif = body.path("customerId");
                if (!"VND".equals(code) || !"CIF".equals(profile.at("/identity/source").textValue())
                        || !cif.isIntegralNumber() || !cif.canConvertToLong() || cif.longValue() < 0
                        || body.has("externalId") || body.has("source") || body.has("amountMinor")) {
                    throw new InvalidField("legacy");
                }
                customer = new Customer("CIF", cif.asText());
            } else {
                if (body.has("customerId") || body.has("amount")) throw new InvalidField("identity");
                customer = customer(body);
            }
            String unit = legacy ? "amount" : "amountMinor";
            JsonNode amount = body.path(unit);
            if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.longValue() <= 0) {
                throw new InvalidField(unit);
            }
            var payout = new Payout(order, customer, body.path("accountNumber").textValue(),
                    new Money(amount.longValue(), code));
            replyReceipt(request, bank.submit(payout));
        } else if (bank != null && method.equals("GET") && path.startsWith("/disbursements/")) {
            replyReceipt(request, bank.lookup(path.substring("/disbursements/".length())));
        } else {
            reply(request, 404, Map.of("code", "UNSUPPORTED"));
        }
    }

    private Customer customer(JsonNode body) {
        var identity = profile.path("identity");
        var value = new Customer(body.path("source").textValue(), body.path("externalId").textValue());
        if (!value.source().equals(identity.path("source").textValue())) throw new InvalidField("source");
        boolean valid = switch (identity.path("format").asText()) {
            case "UUID" -> value.externalId().matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
            case "CIF" -> value.externalId().matches("[0-9]+");
            case "TEXT" -> true;
            default -> false;
        };
        if (!valid) throw new InvalidField("externalId");
        return value;
    }

    private String currency(JsonNode body) {
        String code = body.path("currency").textValue();
        if (code == null || !profile.path("currencies").has(code)) throw new InvalidField("currency");
        return code;
    }

    private static JsonNode read(HttpExchange request) throws IOException {
        byte[] bytes = request.getRequestBody().readNBytes(65537);
        if (bytes.length > 65536) throw new InvalidField("body");
        JsonNode body = JSON.readTree(bytes);
        if (body == null || !body.isObject()) throw new InvalidField("body");
        return body;
    }

    private static void replyReceipt(HttpExchange exchange, Receipt receipt) throws IOException {
        reply(exchange, receipt.status() == Status.PENDING ? 202 : 200, receipt);
    }

    private static void reply(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
