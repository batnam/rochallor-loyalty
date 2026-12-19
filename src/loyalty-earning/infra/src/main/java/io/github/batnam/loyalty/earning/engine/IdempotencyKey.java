package io.github.batnam.loyalty.earning.engine;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

import java.time.Instant;

/** One immutable member, rule snapshot and delivery per source event and program. */
@IdClass(IdempotencyKey.Target.class)
@Entity
@Table(name = "idempotency_key")
public class IdempotencyKey {
    public record Target(String eventId, Long programId) implements java.io.Serializable {}


    @Id
    @Column(name = "event_id", updatable = false)
    private String eventId;

    @Column(name = "member_id", nullable = false, updatable = false)
    private Long memberId;

    @Id
    @Column(name = "program_id", nullable = false, updatable = false)
    private Long programId;

    @Column(name = "processed_at", nullable = false, updatable = false, insertable = false)
    private Instant processedAt;

    @Column(name = "rule_versions", updatable = false)
    private String ruleVersions;

    @Column(name = "evaluation", updatable = false)
    private String evaluation;

    @Column(name = "pending_request")
    private String pendingRequest;

    @Column(name = "next_attempt")
    private Instant nextAttempt;

    protected IdempotencyKey() {
    }

    public static IdempotencyKey of(String eventId, Long memberId, Long programId, String request, String versions) {
        IdempotencyKey k = new IdempotencyKey();
        k.eventId = eventId;
        k.memberId = memberId;
        k.programId = programId;
        k.pendingRequest = request;
        k.evaluation = request;
        k.ruleVersions = versions;
        k.nextAttempt = Instant.now().plusSeconds(30);
        return k;
    }

    public String getRuleVersions() { return ruleVersions; }
    public String getPendingRequest() { return pendingRequest; }
    public String getEventId() { return eventId; }
    public Long getMemberId() { return memberId; }
    public Long getProgramId() { return programId; }
    public Instant getProcessedAt() { return processedAt; }
}
