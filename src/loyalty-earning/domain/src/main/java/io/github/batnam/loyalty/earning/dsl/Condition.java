package io.github.batnam.loyalty.earning.dsl;

import java.math.BigDecimal;
import java.util.List;

/**
 * One cell of a decision-table row's predicate: a single comparison against one event-payload field
 * (earning-rule.schema.json {@code condition}). Sealed — the closed operator set is the whole point of
 * a constrained, non-Turing-complete DSL (L3 §7).
 *
 * <p>Matching rules: a non-{@link Wildcard} condition on an <b>absent</b> field never matches.
 * Comparisons coerce both sides to decimal values when both are numeric; equality/membership compare
 * numerically when both numeric, else by string value.
 */
public sealed interface Condition {

    boolean test(Object fieldValue);

    /** {@code "*"} — matches any value, present or not. The catch-all / else branch. */
    record Wildcard() implements Condition {
        @Override public boolean test(Object v) { return true; }
    }

    record Eq(Object expected) implements Condition {
        @Override public boolean test(Object v) { return v != null && equalsCoerced(v, expected); }
    }

    record Ne(Object expected) implements Condition {
        @Override public boolean test(Object v) { return present(v) && !equalsCoerced(v, expected); }
    }

    record In(List<Object> options) implements Condition {
        @Override public boolean test(Object v) {
            return v != null && options.stream().anyMatch(o -> equalsCoerced(v, o));
        }
    }

    record Nin(List<Object> options) implements Condition {
        @Override public boolean test(Object v) {
            return present(v) && options.stream().noneMatch(o -> equalsCoerced(v, o));
        }
    }

    record Gt(BigDecimal bound) implements Condition {
        @Override public boolean test(Object v) { return isNumber(v) && decimal(v).compareTo(bound) > 0; }
    }

    record Gte(BigDecimal bound) implements Condition {
        @Override public boolean test(Object v) { return isNumber(v) && decimal(v).compareTo(bound) >= 0; }
    }

    record Lt(BigDecimal bound) implements Condition {
        @Override public boolean test(Object v) { return isNumber(v) && decimal(v).compareTo(bound) < 0; }
    }

    record Lte(BigDecimal bound) implements Condition {
        @Override public boolean test(Object v) { return isNumber(v) && decimal(v).compareTo(bound) <= 0; }
    }

    record Between(BigDecimal low, BigDecimal high) implements Condition {
        @Override public boolean test(Object v) {
            return isNumber(v) && decimal(v).compareTo(low) >= 0 && decimal(v).compareTo(high) <= 0;
        }
    }

    // --- coercion helpers ----------------------------------------------------

    private static boolean present(Object value) {
        return value != null && !(value instanceof String text && text.isBlank());
    }

    private static boolean equalsCoerced(Object a, Object b) {
        if (isNumber(a) && isNumber(b)) {
            return decimal(a).compareTo(decimal(b)) == 0;
        }
        return String.valueOf(a).equals(String.valueOf(b));
    }

    static boolean isNumber(Object o) {
        if (o instanceof Number) return true;
        if (o instanceof String s) {
            try { new BigDecimal(s); return true; } catch (NumberFormatException e) { return false; }
        }
        return false;
    }

    static BigDecimal decimal(Object value) {
        return value instanceof BigDecimal number ? number : new BigDecimal(value.toString());
    }
}
