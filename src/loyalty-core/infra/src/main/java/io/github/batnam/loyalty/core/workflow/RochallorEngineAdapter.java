package io.github.batnam.loyalty.core.workflow;

import io.github.batnam.loyalty.core.domain.port.WorkflowEngine;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.util.Map;

/** Instance administration over REST. A bank BPM gateway implements the same wire contract. */
public final class RochallorEngineAdapter implements WorkflowEngine {
    private final RestClient http;

    public RochallorEngineAdapter(String url, String credential) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(2000);
        http = RestClient.builder().baseUrl(url + "/v1/instances")
                .defaultHeader("X-Service-Key", credential).requestFactory(factory).build();
    }

    @Override
    public Page find(String definition, String businessKey) {
        return http.get().uri("?definitionId={definition}&businessKey={key}", definition, businessKey)
                .retrieve().body(Page.class);
    }

    @Override
    public Instance start(String definition, int version, String businessKey) {
        return http.post().body(Map.of("definitionId", definition, "definitionVersion", version,
                "businessKey", businessKey, "variables", Map.of("reference", businessKey)))
                .retrieve().body(Instance.class);
    }

    @Override
    public Instance get(String id) {
        return http.get().uri("/{id}", id).retrieve().body(Instance.class);
    }

    @Override
    public History history(String id) {
        return http.get().uri("/{id}/history", id).retrieve().body(History.class);
    }

    @Override
    public void decide(String id, Map<String, String> result) {
        http.post().uri("/{id}/signals/decision", id).body(result).retrieve().toBodilessEntity();
    }
}
