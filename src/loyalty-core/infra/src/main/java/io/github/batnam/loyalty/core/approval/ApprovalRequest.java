package io.github.batnam.loyalty.core.approval;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/** BEP approval request with the maker, decision actor and target adjustment or draft. */
@Entity
@Table(name = "approval_request")
public class ApprovalRequest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "approval_request_id")
    private Long approvalRequestId;

    @Column(name = "member_id", updatable = false)
    private Long memberId;

    @Column(name = "program_id", nullable = false, updatable = false)
    private Long programId;

    @Column(name = "request_type", nullable = false, updatable = false)
    private String requestType;

    @Column(name = "requested_by", updatable = false)
    private String requestedBy;

    @Column(name = "submission_bank", updatable = false)
    private String submissionBank;
    @Column(name = "submission_key", updatable = false)
    private String submissionKey;
    @Column(name = "expected_version", updatable = false)
    private Integer expectedVersion;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "rule_requirements", updatable = false)
    private java.util.Map<String, Object> requirements;

    public java.util.Map<String, Object> getRequirements() { return requirements; }
    public void pinRequirements(java.util.Map<String, Object> value) { requirements = value; }

    public void identify(String bank, String key, Integer expected) {
        submissionBank = bank;
        submissionKey = key;
        expectedVersion = expected;
    }

    public boolean sameSubmission(String actor, String type, long id, Integer version) {
        return actor.equals(requestedBy) && type.equals(requestType) && Long.valueOf(id).equals(targetId)
                && java.util.Objects.equals(expectedVersion, version);
    }

    @Column(name = "decided_by")
    private String decidedBy;

    @Column(name = "target_id", updatable = false)
    private Long targetId;

    @Column(name = "target_version", updatable = false)
    private Integer targetVersion;

    @Column(name = "qualifying_delta")
    private Long qualifyingDelta;

    @Column(name = "redeemable_delta")
    private Long redeemableDelta;

    @Column(name = "reason")
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private ApprovalStatus status = ApprovalStatus.PENDING;

    @Column(name = "bep_approval_ref")
    private String bepApprovalRef;

    @Column(name = "ledger_entry_id")
    private Long ledgerEntryId;

    @Column(name = "closure_review_id", updatable = false)
    private Long closureReviewId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.EPOCH;

    protected ApprovalRequest() {
    }

    public static ApprovalRequest adjustment(String actor, Long memberId, Long programId, Long qualifyingDelta,
                                             Long redeemableDelta, String reason) {
        ApprovalRequest a = new ApprovalRequest();
        a.requestedBy = actor;
        a.memberId = memberId;
        a.programId = programId;
        a.requestType = "ADJUSTMENT";
        a.qualifyingDelta = qualifyingDelta;
        a.redeemableDelta = redeemableDelta;
        a.reason = reason;
        a.status = ApprovalStatus.PENDING;
        a.updatedAt = Instant.now();
        return a;
    }

    public static ApprovalRequest activation(String actor, String type, long programId, long targetId, int version) {
        ApprovalRequest request = new ApprovalRequest();
        request.requestedBy = actor;
        request.requestType = type;
        request.programId = programId;
        request.targetId = targetId;
        request.targetVersion = version;
        request.updatedAt = Instant.now();
        return request;
    }

    public Integer getTargetVersion() { return targetVersion; }

    public void beginActivation(String actor, String reference) {
        this.decidedBy = actor;
        this.status = ApprovalStatus.APPLYING;
        this.bepApprovalRef = fingerprint(reference);
        this.updatedAt = Instant.now();
    }

    public void activationConflict() {
        this.status = ApprovalStatus.REVIEW;
        this.updatedAt = Instant.now();
    }

    public Long getTargetId() { return targetId; }

    public void apply(String actor, String bepApprovalRef, Long ledgerEntryId) {
        this.decidedBy = actor;
        this.status = ApprovalStatus.APPLIED;
        this.bepApprovalRef = fingerprint(bepApprovalRef);
        this.ledgerEntryId = ledgerEntryId;
        this.updatedAt = Instant.now();
    }

    public void reject(String actor, String bepApprovalRef) {
        this.decidedBy = actor;
        this.status = ApprovalStatus.REJECTED;
        this.bepApprovalRef = fingerprint(bepApprovalRef);
        this.updatedAt = Instant.now();
    }

    public String getRequestedBy() { return requestedBy; }
    public String getDecidedBy() { return decidedBy; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public boolean isPending() { return status == ApprovalStatus.PENDING; }

    public Long getApprovalRequestId() { return approvalRequestId; }
    public Long getMemberId() { return memberId; }
    public Long getProgramId() { return programId; }
    public String getRequestType() { return requestType; }
    public Long getQualifyingDelta() { return qualifyingDelta; }
    public Long getRedeemableDelta() { return redeemableDelta; }
    public String getReason() { return reason; }
    public ApprovalStatus getStatus() { return status; }
    /** Only the request reference can leave Core. Decision credentials are for replay checks only. */
    public String getBepApprovalRef() {
        return bepApprovalRef == null ? null : "approval-" + approvalRequestId;
    }

    public boolean matchesDecision(String reference) {
        if (bepApprovalRef == null) return false;
        // Pre-upgrade records stored the original BEP reference.
        return bepApprovalRef.equals(bepApprovalRef.startsWith("sha256:") ? fingerprint(reference) : reference);
    }

    private static String fingerprint(String reference) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(reference.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
    public Long getLedgerEntryId() { return ledgerEntryId; }
    public Long getClosureReviewId() { return closureReviewId; }
    public void linkClosureReview(long id) { closureReviewId = id; }
}
