package io.github.batnam.loyalty.earning.policy;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;

import static io.github.batnam.loyalty.earning.policy.Awards.*;
import static org.assertj.core.api.Assertions.assertThat;

class AwardsTest {
    private Candidate item(String key, int priority, Long points) {
        return new Candidate(key, "offers", priority, points);
    }

    @Test void aDepletedBenefitCannotWinAndOnlyWinnersConsumeCapacity() {
        var result = allocate(List.of(item("A", 1, 0L), item("B", 2, 120L)), Map.of("offers", Mode.BEST_OF),
                500, false, false);
        assertThat(result.grants()).containsExactly(Map.entry("B",120L));
    }

    @Test void groupSelectionPrecedesDivisionOfTheSharedLimit() {
        var candidates = List.of(new Candidate("base", "base", 0, 100L), item("gold", 1, 50L),
                item("weekend", 2, 100L), item("extra", 3, 200L));
        var stack = Map.of("base", Mode.STACK, "offers", Mode.STACK);
        assertThat(allocate(candidates, stack, 500, false, true).grants())
                .isEqualTo(Map.of("base", 100L, "gold", 50L, "weekend", 100L, "extra", 200L));
        assertThat(allocate(candidates, Map.of("base", Mode.STACK, "offers", Mode.BEST_OF), 500, false, true).grants())
                .isEqualTo(Map.of("base", 100L, "extra", 200L));
        assertThat(allocate(candidates, Map.of("base", Mode.STACK, "offers", Mode.PRIORITY), 500, false, true).grants())
                .isEqualTo(Map.of("base", 100L, "gold", 50L));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                allocate(candidates, Map.of("base", Mode.STACK, "offers", Mode.EXCLUSIVE), 500, false, true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exclusive");
        var three = candidates.subList(0, 3);
        assertThat(allocate(three, stack, 150, false, true).grants()).isEqualTo(Map.of("base", 100L, "gold", 50L));
        assertThat(allocate(three, stack, 150, true, true).grants())
                .isEqualTo(Map.of("base", 60L, "gold", 30L, "weekend", 60L));
    }

    @Test void divideTheRemainderByPriorityAndWaitOnlyForCompetingGroups() {
        var modes = Map.of("offers", Mode.STACK, "base", Mode.STACK);
        var all = List.of(item("C", 3, 50L), item("A", 1, 50L), item("B", 2, 50L));
        assertThat(allocate(all, modes, 100, true, true).grants())
                .isEqualTo(Map.of("A", 34L, "B", 33L, "C", 33L));
        var incomplete = List.of(new Candidate("base", "base", 0, 100L), item("A", 1, null), item("B", 2, 30L));
        assertThat(allocate(incomplete, modes, 150, false, true).grants()).isEmpty();
        assertThat(allocate(incomplete, modes, Long.MAX_VALUE, false, false).grants()).isEqualTo(Map.of("base", 100L));
    }
}
