package io.github.batnam.loyalty.adminbff.client;

import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.FraudAlertPage;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Reads the member-scoped velocity alerts stored in Core. */
@Component
public class FraudClient {

    private final RestClient core;

    public FraudClient(@Qualifier("coreRestClient") RestClient coreRestClient) {
        this.core = coreRestClient;
    }

    public FraudAlertPage listAlerts(Long programId, String cursor, Integer limit) {
        return core.get()
                .uri(uri -> {
                    uri.path("/fraud/alerts");
                    if (programId != null) {
                        uri.queryParam("programId", programId);
                    }
                    if (cursor != null) {
                        uri.queryParam("cursor", cursor);
                    }
                    if (limit != null) {
                        uri.queryParam("limit", limit);
                    }
                    return uri.build();
                })
                .retrieve()
                .body(FraudAlertPage.class);
    }
}
