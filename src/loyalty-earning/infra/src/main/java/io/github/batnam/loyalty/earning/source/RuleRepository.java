package io.github.batnam.loyalty.earning.source;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RuleRepository extends JpaRepository<EarningRule, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<EarningRule> findByRuleId(Long id);

    List<EarningRule> findByProgramId(Long programId);

    List<EarningRule> findByProgramIdAndStatus(Long programId, RuleStatus status);

    @Query(value = """
            select r.program_id from (
                select distinct on (r.program_id) r.program_id, r.effective_to, r.dsl_json
                from earning_rule r join earn_source s using (earn_source_id)
                where s.earn_source_code=:source and r.policy_epoch is not null and r.effective_from<=:at
                order by r.program_id,r.effective_from desc
            ) r where (r.effective_to is null or r.effective_to>:at)
                    and not coalesce((r.dsl_json->>'shadow')::boolean,false)
                    and ((r.dsl_json->>'lookbackHours')::int>0 or (r.dsl_json->>'rejoinHours')::int>0)
            """, nativeQuery = true)
    List<Long> enrollmentPrograms(@Param("source") String source, @Param("at") Instant at);

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:scope, 29))", nativeQuery = true)
    int lockPolicy(@Param("scope") String scope);

    @Query("""
            select r from EarningRule r where r.programId = :program and r.earnSourceId = :source
                and r.policyEpoch is not null and r.effectiveFrom <= :at
                order by r.effectiveFrom desc limit 1
            """)
    Optional<EarningRule> policyAt(@Param("program") long program, @Param("source") long source,
                                    @Param("at") Instant at);

    Optional<EarningRule> findFirstByProgramIdAndEarnSourceIdAndPolicyEpochIsNotNullOrderByEffectiveFromDesc(
            long program, long source);

    /**
     * Hot-path resolution: ACTIVE rules for a (program, source) whose validity window contains
     * {@code now}. Multiple may match — each fires and contributes its own Ledger entry (CONTEXT.md
     * "Conflict" = sum).
     */
    @Query("""
            SELECT r FROM EarningRule r
            WHERE r.programId = :programId AND r.earnSourceId = :earnSourceId AND r.status = 'ACTIVE' AND r.policyEpoch IS NULL
              AND (r.effectiveFrom IS NULL OR r.effectiveFrom <= :now)
              AND (r.effectiveTo   IS NULL OR r.effectiveTo   >= :now)
            ORDER BY r.ruleId
            """)
    List<EarningRule> findActiveForSource(@Param("programId") Long programId,
                                          @Param("earnSourceId") Long earnSourceId,
                                          @Param("now") Instant now);
}
