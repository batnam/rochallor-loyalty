package io.github.batnam.loyalty.earning.dsl;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * The DSL Interpreter (C4 L3 §4 component 5) — a <b>pure function</b> with no I/O and no side effects,
 * which is what lets the hot path and the dry-run evaluator share it and what makes the rule semantics
 * unit-testable in isolation.
 *
 * <p>Evaluation order, per earning-rule.schema.json:
 * <ol>
 *   <li>walk rows; a row fires when every field condition matches (implicit AND);</li>
 *   <li>per matching row, compute points: RATE = {@code amount/perAmount × points}, FIXED = {@code points};
 *       then × tier multiplier (if {@code tierMultiplier}); then round ({@code FLOOR|ROUND|CEIL});</li>
 *   <li>route points to the row's selected balance(s);</li>
 *   <li>{@code hitPolicy}: FIRST stops at the first match, COLLECT sums every match;</li>
 *   <li>finally clamp each balance to {@code caps.perEventMax} (applied per balance — see note).</li>
 * </ol>
 *
 * <p><b>perEventMax note:</b> the schema calls it "max points this rule may award from a single
 * event". With the common {@code balances:[qualifying,redeemable]} this equals clamping the award;
 * when a rule splits balances across rows we clamp each balance independently — a deliberate v1
 * simplification documented in DETAILED-DESIGN.
 */
public class DslInterpreter {

    public EarnOutcome evaluate(RuleDsl dsl, Map<String, Object> payload, MemberContext ctx) {
        long qualifying = 0;
        long redeemable = 0;
        boolean proportional = true;

        for (RuleDsl.Row row : dsl.rows()) {
            if (!row.matches(payload)) {
                continue;
            }
            Condition amount = row.when().get("amount");
            proportional &= row.earn().type() == RuleDsl.EarnType.RATE
                    && (amount == null || amount instanceof Condition.Wildcard);
            long pts = rowPoints(dsl, row.earn(), payload, ctx);
            if (row.earn().balances().contains(RuleDsl.Balance.qualifying)) {
                qualifying = Math.addExact(qualifying, pts);
            }
            if (row.earn().balances().contains(RuleDsl.Balance.redeemable)) {
                redeemable = Math.addExact(redeemable, pts);
            }
            if (dsl.hitPolicy() == RuleDsl.HitPolicy.FIRST) {
                break;
            }
        }

        Integer perEventMax = dsl.caps().perEventMax();
        if (perEventMax != null) {
            qualifying = Math.min(qualifying, perEventMax);
            redeemable = Math.min(redeemable, perEventMax);
        }
        return new EarnOutcome(qualifying, redeemable, proportional);
    }

    private long rowPoints(RuleDsl dsl, RuleDsl.Earn earn, Map<String, Object> payload, MemberContext ctx) {
        BigDecimal numerator = earn.points();
        BigDecimal denominator = BigDecimal.ONE;
        if (earn.type() == RuleDsl.EarnType.RATE) {
            Object amount = payload.get("amount");
            if (!Condition.isNumber(amount)) return 0;
            numerator = numerator.multiply(Condition.decimal(amount));
            denominator = earn.perAmount();
        }
        if (dsl.tierMultiplier()) numerator = numerator.multiply(BigDecimal.valueOf(ctx.multiplier()));
        RoundingMode mode = switch (dsl.rounding()) {
            case FLOOR -> RoundingMode.FLOOR;
            case CEIL -> RoundingMode.CEILING;
            case ROUND -> RoundingMode.HALF_UP;
        };
        return numerator.divide(denominator, 0, mode).longValueExact();
    }
}
