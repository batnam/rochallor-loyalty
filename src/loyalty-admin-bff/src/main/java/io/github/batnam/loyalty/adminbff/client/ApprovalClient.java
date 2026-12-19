package io.github.batnam.loyalty.adminbff.client;

import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.ApprovalConfirmRequest;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.ApprovalCreateRequest;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.ApprovalRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;

/** Forwards operator identity and BEP decisions to the approval store in Core. */
@Component
public class ApprovalClient {

    private final RestClient core;

    public ApprovalClient(@Qualifier("coreRestClient") RestClient coreRestClient) {
        this.core = coreRestClient;
    }

    public ApprovalRequest create(String actor, ApprovalCreateRequest req) {
        return create(actor, req, null, null);
    }

    public ApprovalRequest create(String actor, ApprovalCreateRequest req, String key, Integer version) {
        var call = core.post().uri("/approval-requests").header("X-Actor-Id", actor);
        if (key != null) call.header("Idempotency-Key", key);
        if (version != null) call.header("X-Expected-Version", version.toString());
        return call.body(req)
                .retrieve()
                .body(ApprovalRequest.class);
    }

    public List<ApprovalRequest> list(String status, String type) {
        return core.get()
                .uri(uri -> {
                    uri.path("/approval-requests");
                    if (status != null) {
                        uri.queryParam("status", status);
                    }
                    if (type != null) {
                        uri.queryParam("type", type);
                    }
                    return uri.build();
                })
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public ApprovalRequest confirm(String actor, long requestId, ApprovalConfirmRequest req) {
        return core.post()
                .uri("/approval-requests/{requestId}/confirm", requestId)
                .header("X-Actor-Id", actor)
                .body(req)
                .retrieve()
                .body(ApprovalRequest.class);
    }
}
