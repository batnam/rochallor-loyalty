package io.github.batnam.loyalty.earning.replay;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface EarnEventLogRepository extends JpaRepository<EarnEventLog, String> {

    /**
     * Persist a consumed event, ignoring replays (PK conflict on event_id). Native upsert avoids a
     * read-before-write and keeps the consumer idempotent on the replay store.
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query(value = """
            INSERT INTO earn_event_log (event_id, source, customer_id, payload, occurred_at)
            VALUES (:eventId, :source, :customerId, CAST(:payload AS jsonb), :occurredAt)
            ON CONFLICT (event_id) DO NOTHING
            """, nativeQuery = true)
    void insertIgnore(@Param("eventId") String eventId, @Param("source") String source,
                      @Param("customerId") long customerId, @Param("payload") String payload,
                      @Param("occurredAt") Instant occurredAt);

    @Query(value = """
            select exists(select 1 from earn_event_log where event_id=:eventId and source=:source
                and customer_id=:customerId and payload=cast(:payload as jsonb) and occurred_at=:occurredAt)
            """, nativeQuery = true)
    boolean matches(@Param("eventId") String eventId, @Param("source") String source,
                    @Param("customerId") long customerId, @Param("payload") String payload,
                    @Param("occurredAt") Instant occurredAt);

    @Query(value = "select resolution from earn_event_log where event_id=:eventId", nativeQuery = true)
    String resolution(@Param("eventId") String eventId);

    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query(value = "update earn_event_log set resolution=:value where event_id=:id and (resolution is null or resolution='PLANNED')",
            nativeQuery = true)
    void resolve(@Param("id") String eventId, @Param("value") String resolution);

    @Query(value = "select target_snapshot from earn_event_log where event_id=:id", nativeQuery = true)
    String plan(@Param("id") String eventId);

    @Modifying
    @Query(value = "update earn_event_log set target_snapshot=:plan, resolution='PLANNED' where event_id=:id and resolution is null",
            nativeQuery = true)
    int freeze(@Param("id") String eventId, @Param("plan") String plan);

    @org.springframework.transaction.annotation.Transactional
    @Query(value = """
            update earn_event_log set next_resolution=now()+:seconds * interval '1 second'
             where event_id in (select event_id from earn_event_log
                where (resolution is null or resolution='PLANNED') and next_resolution <= now()
                order by next_resolution limit :batch for update skip locked)
            returning event_id
            """, nativeQuery = true)
    List<String> claimUnresolved(@Param("batch") int batch, @Param("seconds") int seconds);

    @Query(value = """
            select l.* from earn_event_log l join idempotency_key k on k.event_id=l.event_id
             where k.program_id=:program and l.source=:source and l.occurred_at between :start and :end
             order by l.occurred_at,l.event_id
            """, nativeQuery = true)
    List<EarnEventLog> programEvents(@Param("program") long program, @Param("source") String source,
                                     @Param("start") Instant start, @Param("end") Instant end);

    /** Dry-run window: events for a source within [from, to], oldest first. */
    List<EarnEventLog> findBySourceAndOccurredAtBetweenOrderByOccurredAtAsc(
            String source, Instant from, Instant to);
}
