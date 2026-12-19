package io.github.batnam.loyalty.mobilebff.api;

import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.Balance;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.EnrolledProgram;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.RedeemRequest;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.RedemptionResult;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.TcsRequest;
import io.github.batnam.loyalty.mobilebff.client.CoreClient;
import io.github.batnam.loyalty.mobilebff.client.RedemptionClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The lab gateway supplies both identity headers. Only opt-in may create a mapping. */
@RestController
@RequestMapping("/v2")
public class ExternalCustomerController {
    private final CoreClient core;
    private final RedemptionClient redemption;

    public ExternalCustomerController(CoreClient core, RedemptionClient redemption) {
        this.core = core;
        this.redemption = redemption;
    }

    @PostMapping("/me/programs/{programId}/opt-in")
    public EnrolledProgram optIn(@RequestHeader("X-Identity-Source") String source,
                                 @RequestHeader("X-External-Customer-Id") String externalId,
                                 @PathVariable long programId, @RequestBody TcsRequest request) {
        if (request.customerId() != null || request.tcsVersion() == null) {
            throw new IllegalArgumentException("send only the accepted terms version");
        }
        return core.optIn(core.resolve(source, externalId, true), programId, request.tcsVersion());
    }

    @PostMapping("/me/programs/{programId}/opt-out")
    public ResponseEntity<Void> optOut(@RequestHeader("X-Identity-Source") String source,
                                       @RequestHeader("X-External-Customer-Id") String externalId,
                                       @PathVariable long programId) {
        core.optOut(core.resolve(source, externalId, false), programId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me/programs/{programId}/balance")
    public Balance balance(@RequestHeader("X-Identity-Source") String source,
                           @RequestHeader("X-External-Customer-Id") String externalId,
                           @PathVariable long programId) {
        return core.getBalance(core.resolve(source, externalId, false), programId);
    }

    @GetMapping("/me/programs/{programId}/transactions")
    public io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.TransactionPage transactions(
            @RequestHeader("X-Identity-Source") String source,
            @RequestHeader("X-External-Customer-Id") String externalId, @PathVariable long programId,
            @org.springframework.web.bind.annotation.RequestParam(required = false) String cursor,
            @org.springframework.web.bind.annotation.RequestParam(required = false) Integer limit) {
        return core.listTransactions(core.resolve(source, externalId, false), programId, cursor, limit);
    }

    @GetMapping("/me/programs/{programId}/rewards")
    public io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.RewardPage rewards(
            @RequestHeader("X-Identity-Source") String source,
            @RequestHeader("X-External-Customer-Id") String externalId, @PathVariable long programId,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "0") long cursor,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "20") int limit) {
        return redemption.listEligibleRewards(core.resolve(source, externalId, false), programId, cursor, limit);
    }

    @GetMapping("/me/programs/{programId}/redemptions/{id}")
    public RedemptionResult status(@RequestHeader("X-Identity-Source") String source,
                                   @RequestHeader("X-External-Customer-Id") String externalId,
                                   @PathVariable long programId, @PathVariable long id) {
        long member = core.memberId(core.resolve(source, externalId, false), programId);
        return redemption.getRedemptionForMember(id, member, programId);
    }

    @PostMapping("/redemptions")
    public ResponseEntity<RedemptionResult> redeem(@RequestHeader("X-Identity-Source") String source,
                                                  @RequestHeader("X-External-Customer-Id") String externalId,
                                                  @RequestHeader("Idempotency-Key") String key,
                                                  @RequestHeader(value = "X-Step-Up-Token", required = false) String token,
                                                  @org.springframework.web.bind.annotation.RequestAttribute(
                                                          value = "allowedPrograms", required = false) java.util.Set<Long> scope,
                                                  @RequestBody RedeemRequest request) {
        if (scope != null && !scope.contains(request.programId())) return ResponseEntity.status(403).build();
        if (request.customerId() != null || request.programId() == null || request.rewardId() == null) {
            throw new IllegalArgumentException("supply a program and reward with the gateway identity");
        }
        var outcome = redemption.redeem(core.resolve(source, externalId, false), request.accountNumber(),
                request.programId(), request.rewardId(), request.rewardRevision(), key, token, true);
        return ResponseEntity.status(outcome.statusCode()).body(outcome.result());
    }
}
