package io.github.batnam.loyalty.redemption.reward;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Inventory ops use a single conditional UPDATE — no SELECT-then-UPDATE race. {@link #tryReserve}
 * decrements iff stock remains (0 rows affected => exhausted); {@link #restore} compensates on release.
 */
public interface RewardInventoryRepository extends JpaRepository<RewardInventory, Long> {

    /** The reward row is locked by the caller, including when adding a cap to an unlimited reward. */
    @Modifying
    @Query(value = """
            INSERT INTO reward_inventory(reward_id, total, remaining)
            SELECT :rewardId, :total, :total - count(*) FROM redemption_saga
              WHERE reward_id = :rewardId AND status NOT IN ('RELEASED','FAILED')
            HAVING count(*) <= :total
            ON CONFLICT (reward_id) DO UPDATE
              SET total = excluded.total, remaining = excluded.total - (reward_inventory.total - reward_inventory.remaining),
                  updated_at = now()
              WHERE excluded.total >= reward_inventory.total - reward_inventory.remaining
            """, nativeQuery = true)
    int resize(@Param("rewardId") long rewardId, @Param("total") long total);

    @Modifying
    @Query(value = """
            UPDATE reward_inventory SET remaining = remaining - 1, updated_at = now()
            WHERE reward_id = :rewardId AND remaining >= 1
            """, nativeQuery = true)
    int tryReserve(@Param("rewardId") long rewardId);

    @Modifying
    @Query(value = """
            UPDATE reward_inventory SET remaining = LEAST(remaining + 1, total), updated_at = now()
            WHERE reward_id = :rewardId
            """, nativeQuery = true)
    int restore(@Param("rewardId") long rewardId);
}
