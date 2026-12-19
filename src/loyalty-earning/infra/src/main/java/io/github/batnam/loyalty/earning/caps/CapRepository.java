package io.github.batnam.loyalty.earning.caps;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

/**
 * Single writer of {@code cap_counter}. The cap decision is a single conditional UPDATE
 * ({@code WHERE remaining >= :n}) so it is atomic with no SELECT-then-UPDATE race — "0 rows affected"
 * means the cap is exhausted (L3 §3.2). Counters are lazily created on first use.
 */
public interface CapRepository extends JpaRepository<CapCounter, CapCounter.Key> {

    @Query(value = """
            select coalesce(
                (select remaining from cap_counter where program_id=:program and rule_id=:rule and member_id=:member and window_key=:bucket),
                (select least(remaining,:maximum) from cap_history where program_id=:program and rule_id=:rule and member_id=:member and window_key=:bucket),
                :maximum)
            """, nativeQuery = true)
    long remaining(@Param("program") long program, @Param("rule") long rule, @Param("member") long member,
                   @Param("bucket") String bucket, @Param("maximum") long maximum);

    /** Create the counter at its limit on first use; no-op if it already exists. */
    @Modifying
    @Query(value = """
            INSERT INTO cap_counter (program_id, rule_id, member_id, window_key, remaining, expires_at)
            VALUES (:programId, :ruleId, :memberId, :windowKey, :limit, :expiresAt)
            ON CONFLICT (program_id, rule_id, member_id, window_key) DO NOTHING
            """, nativeQuery = true)
    void ensureCounter(@Param("programId") long programId, @Param("ruleId") long ruleId,
                       @Param("memberId") long memberId, @Param("windowKey") String windowKey,
                       @Param("limit") long limit, @Param("expiresAt") Instant expiresAt);

    /** Old releases purged closed windows without an archive. A prior award rules out first use. */
    @Query(value = """
            select not exists (
                select 1 from cap_counter where program_id=:program and rule_id=:rule and member_id=:member and window_key=:bucket
                union all
                select 1 from cap_history where program_id=:program and rule_id=:rule and member_id=:member and window_key=:bucket
            ) and exists (
                select 1 from idempotency_key k join earn_event_log e using(event_id)
                join earn_source s on s.earn_source_code=e.source
                where k.program_id=:program and k.member_id=:member
                  and e.occurred_at>=:startAt and e.occurred_at<:endAt
                  and (k.evaluation is null or exists (
                      select 1 from jsonb_array_elements(cast(k.evaluation as jsonb)->'grants') g
                       where (:rule<0 or g->>'sourceRef' like '%:'||cast(:rule as text)
                           or g->>'sourceRef' like '%.'||cast(:rule as text))
                         and greatest(cast(g->>'redeemableDelta' as bigint),cast(g->>'qualifyingDelta' as bigint))>0))
                  and (s.earn_source_id=-:rule or (:rule>0 and
                      (k.rule_versions is null or jsonb_exists(cast(k.rule_versions as jsonb),cast(:rule as text)))))
            )
            """, nativeQuery = true)
    boolean missingHistory(@Param("program") long program, @Param("rule") long rule, @Param("member") long member,
                           @Param("bucket") String bucket, @Param("startAt") Instant startAt, @Param("endAt") Instant endAt);

    /** Atomic conditional decrement. Returns rows affected: 1 = applied, 0 = cap exhausted. */
    @Modifying
    @Query(value = """
            UPDATE cap_counter SET remaining = remaining - :n
            WHERE program_id = :programId AND rule_id = :ruleId AND member_id = :memberId
              AND window_key = :windowKey AND remaining >= :n
            """, nativeQuery = true)
    int tryDecrement(@Param("programId") long programId, @Param("ruleId") long ruleId,
                     @Param("memberId") long memberId, @Param("windowKey") String windowKey,
                     @Param("n") long n);

    /**
     * Atomic <b>partial</b> decrement for the Source-Aggregate Cap: consumes {@code LEAST(remaining, :n)}
     * and returns the amount actually consumed (0..n). Single statement — no SELECT-then-UPDATE race.
     * Used to honour the "more restrictive applies" rule where a source cap may absorb only part of a
     * rule's award. The window row must already exist (created via {@link #ensureCounter}).
     */
    @Query(value = """
            WITH before AS (
                SELECT remaining AS old FROM cap_counter
                WHERE program_id = :programId AND rule_id = :ruleId AND member_id = :memberId
                  AND window_key = :windowKey
                FOR UPDATE
            )
            UPDATE cap_counter c SET remaining = c.remaining - LEAST(c.remaining, :n)
            FROM before b
            WHERE c.program_id = :programId AND c.rule_id = :ruleId AND c.member_id = :memberId
              AND c.window_key = :windowKey
            RETURNING LEAST(b.old, :n)
            """, nativeQuery = true)
    long tryConsumePartial(@Param("programId") long programId, @Param("ruleId") long ruleId,
                           @Param("memberId") long memberId, @Param("windowKey") String windowKey,
                           @Param("n") long n);

    /** Compensating re-credit when a later window in the same fire is exhausted. */
    @Modifying
    @Query(value = """
            UPDATE cap_counter SET remaining = remaining + :n
            WHERE program_id = :programId AND rule_id = :ruleId AND member_id = :memberId
              AND window_key = :windowKey
            """, nativeQuery = true)
    void credit(@Param("programId") long programId, @Param("ruleId") long ruleId,
                @Param("memberId") long memberId, @Param("windowKey") String windowKey,
                @Param("n") long n);

    /** Serialize the archive transfer with creation of late counters. */
    @Modifying
    @Query(value = "LOCK TABLE cap_counter IN SHARE ROW EXCLUSIVE MODE", nativeQuery = true)
    void lockForPurge();

    @Modifying
    @Query(value = """
            with expired as (
                delete from cap_counter where expires_at < :now returning *
            )
            insert into cap_history select * from expired
            on conflict (program_id,rule_id,member_id,window_key)
            do update set remaining=excluded.remaining
            """, nativeQuery = true)
    int purgeExpired(@Param("now") Instant now);
}
