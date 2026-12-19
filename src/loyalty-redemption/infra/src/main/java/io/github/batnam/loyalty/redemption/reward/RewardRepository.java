package io.github.batnam.loyalty.redemption.reward;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.List;
import java.util.Optional;

public interface RewardRepository extends JpaRepository<Reward, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Reward> findByRewardId(Long id);

    List<Reward> findByProgramIdOrderByRewardIdAsc(Long programId);

    List<Reward> findByProgramIdAndStatusOrderByRewardIdAsc(Long programId, RewardStatus status);
}
