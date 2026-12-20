package io.github.batnam.loyalty.earning.engine;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface IdempotencyRepository extends JpaRepository<IdempotencyKey, IdempotencyKey.Target> {
    List<IdempotencyKey> findByEventIdOrderByProgramId(String eventId);

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:event, 17))", nativeQuery = true)
    int lockEvent(@Param("event") String event);

    @Modifying
    @Query("""
            update IdempotencyKey k set k.pendingRequest=null, k.nextAttempt=null
             where k.eventId=:event and k.programId=:program and k.pendingRequest=:request
            """)
    int delivered(@Param("event") String event, @Param("program") long program, @Param("request") String request);

    @Query(value = """
            update idempotency_key set next_attempt=now()+:seconds * interval '1 second'
            where (event_id,program_id) in (select event_id,program_id from idempotency_key
                where pending_request is not null and next_attempt <= now()
                order by next_attempt limit :batch for update skip locked)
            returning pending_request
            """, nativeQuery = true)
    List<String> claimPending(@Param("batch") int batch, @Param("seconds") int seconds);
}
