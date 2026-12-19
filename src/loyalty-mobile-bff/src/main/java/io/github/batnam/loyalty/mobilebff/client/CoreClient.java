package io.github.batnam.loyalty.mobilebff.client;

import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.Balance;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.EnrolledProgram;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.ExpiringCohort;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.TierRef;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.TierState;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.TransactionPage;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;

import java.util.List;

/**
 * Anti-Corruption boundary to loyalty-core for the customer membership read/write surface: enrolled
 * programs, opt-in/out + T&Cs, balance, transaction history, tier progress, and expiring cohorts.
 * Resolve the bank customer within the selected Program before addressing a Member.
 */
@Component
public class CoreClient {

    private final RestClient core;

    public CoreClient(@Qualifier("coreRestClient") RestClient coreRestClient) {
        this.core = coreRestClient;
    }

    public long resolve(String source, String externalId, boolean create) {
        return core.post().uri(create ? "/v2/customer-identities" : "/v2/customer-identities/lookup")
                .body(java.util.Map.of("source", source, "externalId", externalId))
                .retrieve().body(Customer.class).customerId();
    }

    private record Customer(long customerId) {}

    public long memberId(long customerId, long programId) {
        return core.get().uri("/members/lookup?programId={program}&customerId={customer}", programId, customerId)
                .retrieve().body(CoreMember.class).memberId();
    }

    public List<EnrolledProgram> listEnrolledPrograms(long customerId) {
        return core.get()
                .uri("/members/programs?customerId={customerId}", customerId)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public EnrolledProgram optIn(long customerId, long programId, int tcsVersion) {
        CoreMember m = core.post().uri("/members")
                .body(new OptInRequest(programId, customerId, tcsVersion))
                .retrieve().body(CoreMember.class);
        return projection(m.memberId(), programId).enrollment();
    }

    public void optOut(long customerId, long programId) {
        core.post().uri("/members/{memberId}/opt-out", memberId(customerId, programId))
                .retrieve().toBodilessEntity();
    }

    public EnrolledProgram acceptTcs(long customerId, long programId, int tcsVersion) {
        long id = memberId(customerId, programId);
        core.post().uri("/members/{memberId}/tcs-acceptance", id)
                .body(new TcsBody(tcsVersion)).retrieve().toBodilessEntity();
        return projection(id, programId).enrollment();
    }

    public Balance getBalance(long customerId, long programId) {
        CoreProjection p = projection(memberId(customerId, programId), programId);
        return new Balance(programId, p.programCode(), p.redeemableBalance(),
                p.effectiveRedeemableBalance(), p.qualifyingBalance());
    }

    public TransactionPage listTransactions(long customerId, long programId, String cursor, Integer limit) {
        long id = memberId(customerId, programId);
        return core.get()
                .uri(uri -> pageUri(uri, "/members/{memberId}/programs/{programId}/ledger",
                        cursor, limit, id, programId))
                .retrieve().body(TransactionPage.class);
    }

    public TierState getTier(long customerId, long programId) {
        CoreProjection p = projection(memberId(customerId, programId), programId);
        return new TierState(programId, p.programCode(), p.tier(), p.nextTier(),
                p.qualifyingBalance(), p.pointsToNextTier(), p.progressPercent());
    }

    private CoreProjection projection(long memberId, long programId) {
        return core.get()
                .uri("/members/{memberId}/programs/{programId}/projection", memberId, programId)
                .retrieve().body(CoreProjection.class);
    }

    public List<ExpiringCohort> listExpiringPoints(long customerId, long programId) {
        return core.get()
                .uri("/members/{memberId}/programs/{programId}/expiring-points",
                        memberId(customerId, programId), programId)
                .retrieve().body(new ParameterizedTypeReference<>() {});
    }

    static java.net.URI pageUri(UriBuilder uri, String path, String cursor, Integer limit, Object... vars) {
        uri.path(path);
        if (cursor != null) {
            uri.queryParam("cursor", cursor);
        }
        if (limit != null) {
            uri.queryParam("limit", limit);
        }
        return uri.build(vars);
    }

    private record TcsBody(int acceptedVersion) {}
    private record OptInRequest(long programId, long customerId, int tcsVersionAccepted) {}
    private record CoreMember(long memberId) {}

    private record CoreProjection(Long programId, String programCode, String status, Integer tcsVersionAccepted,
                                  long redeemableBalance, long effectiveRedeemableBalance,
                                  long qualifyingBalance, TierRef tier, TierRef nextTier,
                                  Long pointsToNextTier, Float progressPercent, String eligibilityStatus) {
        EnrolledProgram enrollment() {
            return new EnrolledProgram(programId, programCode, status, tcsVersionAccepted,
                    eligibilityStatus, redeemableBalance, qualifyingBalance, tier);
        }
    }
}
