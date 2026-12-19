package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.error.EarningException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.Map;

@Component
class ModuleRunner {
    private final RestClient client;
    private final ObjectMapper mapper;

    ModuleRunner(ObjectMapper mapper, @Value("${bank.modules.runner:}") String url,
                 @Value("${bank.modules.runner-key:}") String key) {
        this.mapper = mapper;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(200);
        factory.setReadTimeout(500);
        client = url.isBlank() || key.isBlank() ? null : RestClient.builder().baseUrl(url)
                .requestFactory(factory).defaultHeader("X-Service-Key", key).build();
    }

    int inspect(JsonNode pkg) {
        var result = call("/inspect", pkg, pkg.path("digest").asText());
        if (result.path("tested").asInt() < 2 || !"0.1.0".equals(result.path("sdk").asText()))
            throw invalid();
        return result.path("tested").asInt();
    }

    record Evidence(String id, int version, String digest, String group, String reason, int fuel, long elapsedMs, boolean review, String blockedReason) {}

    Evidence classify(Policy.ModuleRef ref, JsonNode pkg, Object mcc) {
        long start = System.nanoTime();
        if (!(mcc instanceof String code) || !code.matches("[0-9]{4}"))
            throw new EarningException(HttpStatus.UNPROCESSABLE_ENTITY, "MISSING_MCC", "expected four MCC digits");
        var result = call("/classify", Map.of("package", pkg, "mcc", code), ref.digest());
        String group = result.path("group").asText(""), reason = result.path("reason").asText("");
        int fuel = result.path("fuel").asInt(-1);
        if (fuel >= 0 && fuel <= 10000) {
            for (var pair : pkg.path("artifact").path("outputs")) {
                if (group.equals(pair.path("group").asText()) && reason.equals(pair.path("reason").asText()))
                    return new Evidence(ref.id(), ref.version(), ref.digest(), group, reason, fuel,
                            (System.nanoTime() - start) / 1_000_000, false, null);
            }
        }
        throw invalid();
    }

    private JsonNode call(String path, Object input, String digest) {
        if (client == null) throw unavailable();
        try {
            byte[] body = mapper.writeValueAsBytes(input);
            if (body.length > 32768) throw invalid();
            String response = client.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body)
                    .retrieve().body(String.class);
            var result = response == null ? null : mapper.readTree(response);
            if (result == null || !digest.equals(result.path("digest").asText())) throw invalid();
            return result;
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().is4xxClientError()) throw invalid();
            throw unavailable();
        } catch (RestClientException | JsonProcessingException ex) {
            throw unavailable();
        }
    }

    private static EarningException invalid() {
        return new EarningException(HttpStatus.UNPROCESSABLE_ENTITY, "MODULE_INVALID", "module failed verification or execution limits");
    }

    private static EarningException unavailable() {
        return new EarningException(HttpStatus.SERVICE_UNAVAILABLE, "MODULE_UNAVAILABLE", "module runner unavailable");
    }
}
