package io.github.batnam.loyalty.earning.policy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static io.github.batnam.loyalty.earning.policy.Expression.Type.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExpressionTest {
    @Test void typedPredicatesNeverGrantOnAnUnknownExclusion() {
        var types = Map.of("category", TEXT, "amount", NUMBER, "gold", BOOLEAN);
        var predicate = Expression.compile("gold && !(category == 'GAMBLING') && amount >= 20", types, BOOLEAN);
        assertThat(predicate.evaluate(Map.of("gold", true, "amount", 55))).isNull();
        assertThat(predicate.evaluate(Map.of("gold", false))).isEqualTo(false);
        assertThat(predicate.evaluate(Map.of("gold", true, "amount", 55, "category", "FOOD"))).isEqualTo(true);
        assertThatThrownBy(() -> Expression.compile("category == 1", types, BOOLEAN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Expression.compile("category == '1'", types, BOOLEAN)
                .evaluate(Map.of("category", "001"))).isEqualTo(false);
    }

    @Test void exactFormulaHonorsPrecedenceAndBounds() {
        var fields = Map.of("amount", NUMBER);
        var formula = Expression.compile("(amount - 0.1) * 3 / 2 + 1", fields, NUMBER);
        assertThat((BigDecimal) formula.evaluate(Map.of("amount", new BigDecimal("0.3")))).isEqualByComparingTo("1.3");
        assertThat(Expression.compile("amount / 0", fields, NUMBER).evaluate(Map.of("amount", 10))).isNull();
        assertThatThrownBy(() -> Expression.compile("amount * 2", fields, NUMBER, 2))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
