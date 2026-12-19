package io.github.batnam.loyalty.core.approval;

import io.github.batnam.loyalty.core.api.dto.ApprovalDtos.ApprovalResponse;
import io.github.batnam.loyalty.core.error.CoreException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;

/** Confirm the opaque BEP/BPM reference against the immutable change stored in Core. */
@Component
public class BankDecisionVerifier {
    private final RestClient bank;

    public BankDecisionVerifier(@Value("${bank.iam.base-url:}") String url,
                                @Value("${bank.iam.service-key:}") String key) {
        if (url.isBlank() != key.isBlank()) throw new IllegalArgumentException("incomplete bank IAM configuration");
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(3000);
        bank = url.isBlank() ? null : RestClient.builder().baseUrl(url).defaultHeader("X-Service-Key", key)
                .requestFactory(factory).build();
    }

    private record Decision(boolean authorized) {}

    public void verify(ApprovalRequest req, String actor, String decision, String ref) {
        if (bank == null) return;
        var claims = Map.of("actor", actor, "maker", req.getRequestedBy(), "decision", decision,
                "requestId", req.getApprovalRequestId(), "programId", req.getProgramId(), "type", req.getRequestType(),
                "version", req.getTargetVersion() == null ? 1 : req.getTargetVersion(),
                "payload", ApprovalResponse.from(req).payload());
        try {
            var response = bank.post().uri("/approval")
                    .body(Map.of("token", ref, "claims", claims, "key", req.getApprovalRequestId().toString()))
                    .retrieve().body(Decision.class);
            if (response == null || !response.authorized()) {
                throw new CoreException(HttpStatus.FORBIDDEN, "INVALID_DECISION_PROOF", "decision does not match request");
            }
        } catch (RestClientException unavailable) {
            throw new CoreException(HttpStatus.SERVICE_UNAVAILABLE, "APPROVAL_UNAVAILABLE", "cannot verify bank decision");
        }
    }
}
