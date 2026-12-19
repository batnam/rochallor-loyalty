package io.github.batnam.loyalty.earning.policy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static io.github.batnam.loyalty.earning.policy.Expression.Type.*;

/** One versioned decision for a program and source. Counters and effects belong to the caller. */
public record Policy(int dslVersion, String earnSource, Long previousRuleId, boolean shadow,
                     String eligibleWhen, List<Fact> facts, Map<String, Awards.Mode> groups,
                     List<Benefit> benefits, Window window, Long limit, Split split, boolean reset,
                     int lookbackHours, int rejoinHours, int waitingHours, boolean enrollmentRate,
                     int closeAfterHours, int lateHours, boolean restoreCap, boolean floorRedeemable,
                     boolean floorQualifying, Integer maxTokens, Integer requiredApprovals, Integer expiryMonths, String amountCurrency, Integer historyDays,
                     ModuleRef module) {
    public record ModuleRef(String id, int version, String digest) {
        public ModuleRef {
            check(id != null && id.matches("[a-zA-Z][a-zA-Z0-9_.@-]{0,63}") && version > 0
                    && digest != null && digest.matches("[a-f0-9]{64}"), "invalid module reference");
        }
    }
    public enum Window { DAY, MONTH, LIFE }
    public enum Split { PRIORITY, PROPORTIONAL }
    public enum Balance { QUALIFYING, REDEEMABLE, BOTH }
    public record Fact(String name, Expression.Type type, int version, String expression,
                       String source, String field, Integer maxAgeSeconds, String unit) {}
    public record Benefit(String key, String group, int priority, String when, String points,
                          Balance balance, Long cap, Integer maxUses, boolean proportional) {}

    private static final Map<String, Expression.Type> FIELDS = Map.ofEntries(
            Map.entry("amount", NUMBER), Map.entry("currency", TEXT), Map.entry("tier", TEXT),
            Map.entry("multiplier", NUMBER), Map.entry("membershipHours", NUMBER),
            Map.entry("merchantCategory", TEXT), Map.entry("mcc", TEXT), Map.entry("paymentType", TEXT),
            Map.entry("termMonths", NUMBER), Map.entry("dayOfWeek", NUMBER), Map.entry("hour", NUMBER),
            Map.entry("channel", TEXT), Map.entry("country", TEXT), Map.entry("merchantId", TEXT));

    public Policy {
        check(dslVersion == 2 && valid(earnSource), "invalid policy version or source");
        check(module == null || "CARD_SPEND".equals(earnSource), "unsupported module source");
        check(previousRuleId == null || previousRuleId > 0, "invalid previous rule");
        facts = facts == null ? List.of() : List.copyOf(facts);
        check(groups != null && benefits != null && !benefits.isEmpty() && benefits.size() <= 64
                && facts.size() <= 64 && groups.size() <= 64, "invalid groups, facts or benefits");
        benefits = List.copyOf(benefits);
        groups = Map.copyOf(groups);
        window = window == null ? Window.DAY : window;
        split = split == null ? Split.PRIORITY : split;
        eligibleWhen = eligibleWhen == null ? "true" : eligibleWhen;
        maxTokens = maxTokens == null ? 128 : maxTokens;
        requiredApprovals = requiredApprovals == null ? 1 : requiredApprovals;
        check(requiredApprovals >= 1 && requiredApprovals <= 10, "invalid approval count");
        check(expiryMonths == null || expiryMonths >= 1 && expiryMonths <= 1200, "invalid expiry months");
        check(limit == null || limit >= 0, "negative limit");
        check(lookbackHours >= 0 && rejoinHours >= 0 && waitingHours >= 0 && closeAfterHours >= 0
                && lateHours >= 0 && Math.max(Math.max(lookbackHours, rejoinHours), waitingHours) <= 8760
                && Math.max(closeAfterHours, lateHours) <= 8760, "invalid duration");
        if (historyDays != null) {
            int closeWindow = closeAfterHours == 0 ? 0 : window == Window.MONTH ? 31 : 1;
            check(historyDays >= 30 && historyDays <= 36500
                    && (historyDays - closeWindow) * 24 >= closeAfterHours + lateHours
                    && historyDays * 24 >= Math.max(lookbackHours, rejoinHours), "invalid history retention");
        }
        check(window != Window.LIFE || closeAfterHours == 0, "lifetime has no closing date");
        Map<String, Expression.Type> types = new HashMap<>(FIELDS);
        if (module != null) types.put("moduleGroup", TEXT);
        check(amountCurrency == null || amountCurrency.matches("[A-Z]{3}"), "invalid amount currency");
        boolean measured = amountCurrency != null || facts.stream().anyMatch(f -> f.unit != null);
        Map<String, String> measures = new HashMap<>();
        measures.put("amount", amountCurrency == null ? "MONEY" : amountCurrency);
        measures.put("membershipHours", "HOUR");
        measures.put("termMonths", "MONTH");
        measures.put("multiplier", "SCALAR");
        measures.put("hour", "HOUR");
        measures.put("dayOfWeek", "SCALAR");
        for (Fact fact : facts) {
            check(fact.unit == null || fact.type == NUMBER && fact.unit.matches("[A-Z][A-Z_0-9]{0,31}"), "invalid unit");
            String unit = fact.unit;
            check(valid(fact.name) && !types.containsKey(fact.name) && fact.version > 0 && fact.type != null,
                    "duplicate or invalid fact");
            if (fact.expression != null) {
                check(fact.source == null && fact.field == null, "ambiguous fact source");
                var inferred = Expression.compile(fact.expression, types, fact.type, maxTokens, measures).unit();
                check(unit == null || inferred == null || unit.equals(inferred), "derived unit mismatch");
                if (unit == null) unit = inferred;
            } else {
                check(valid(fact.source) && valid(fact.field) && fact.maxAgeSeconds != null
                        && fact.maxAgeSeconds > 0, "invalid fact mapping");
            }
            if (fact.type == NUMBER) measures.put(fact.name, unit == null ? "SCALAR" : unit);
            types.put(fact.name, fact.type);
        }
        Expression.compile(eligibleWhen, types, BOOLEAN, maxTokens, measures);
        var priorities = new HashSet<Integer>();
        var keys = new HashSet<String>();
        var units = new HashMap<String, Balance>();
        for (Benefit b : benefits) {
            check(valid(b.key) && valid(b.group) && groups.containsKey(b.group) && keys.add(b.key)
                    && priorities.add(b.priority) && b.priority >= 0 && b.balance != null,
                    "invalid benefit or duplicate priority");
            check((b.cap == null || b.cap >= 0) && (b.maxUses == null || b.maxUses > 0), "invalid cap");
            if (groups.get(b.group) == Awards.Mode.BEST_OF) {
                units.putIfAbsent(b.group, b.balance);
                check(units.get(b.group) == b.balance, "incomparable balances in BEST_OF");
            }
            Expression.compile(b.when, types, BOOLEAN, maxTokens, measures);
            String resultUnit = Expression.compile(b.points, types, NUMBER, maxTokens, measures).unit();
            // Existing unpriced v2 formulas implicitly convert the transaction amount to points.
            check(resultUnit == null || resultUnit.equals("SCALAR") || resultUnit.equals("POINT")
                    || !measured && resultUnit.equals("MONEY"),
                    "convert measured quantities to points before posting");
        }
    }

    // Only publish EXCLUSIVE when disjointness is provable. Runtime still checks every match.
    public void checkExclusiveGroups() {
        for (int i = 0; i < benefits.size(); i++) {
            Benefit a = benefits.get(i);
            if (groups.get(a.group) != Awards.Mode.EXCLUSIVE) continue;
            for (Benefit b : benefits.subList(0, i)) {
                if (a.group.equals(b.group) && !disjoint(a.when, b.when))
                    throw new IllegalArgumentException("unresolved EXCLUSIVE conflict: " + a.key + ", " + b.key);
            }
        }
    }

    private static final java.util.regex.Pattern COMPARISON = java.util.regex.Pattern.compile(
            "([a-zA-Z_][a-zA-Z_0-9]*)\\s*(==|!=|>=|<=|>|<)\\s*('[^']*'|true|false|[0-9]+(?:\\.[0-9]+)?)");

    private static boolean disjoint(String left, String right) {
        if (left.strip().equals("false") || right.strip().equals("false")) return true;
        var a = COMPARISON.matcher(left.strip());
        var b = COMPARISON.matcher(right.strip());
        if (!a.matches() || !b.matches() || !a.group(1).equals(b.group(1))) return false;
        String x = a.group(3), y = b.group(3);
        int cmp = Character.isDigit(x.charAt(0)) ? new BigDecimal(x).compareTo(new BigDecimal(y)) : x.compareTo(y);
        String op = a.group(2), other = b.group(2);
        if (op.equals("==")) return excludes(other, cmp);
        if (other.equals("==")) return excludes(op, -cmp);
        if (op.startsWith("<") && other.startsWith(">"))
            return cmp < 0 || cmp == 0 && (op.equals("<") || other.equals(">"));
        if (op.startsWith(">") && other.startsWith("<"))
            return cmp > 0 || cmp == 0 && (op.equals(">") || other.equals("<"));
        return false;
    }

    private static boolean excludes(String operator, int cmp) {
        return switch (operator) {
            case "==" -> cmp != 0;
            case "!=" -> cmp == 0;
            case "<" -> cmp >= 0;
            case ">" -> cmp <= 0;
            case "<=" -> cmp > 0;
            case ">=" -> cmp < 0;
            default -> false;
        };
    }

    private static boolean valid(String name) {
        return name != null && name.matches("[a-zA-Z_][a-zA-Z_0-9]{0,63}")
                && !name.equals("true") && !name.equals("false");
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    /** Each counter is keyed by the stable benefit key or key + ".uses". */
    public Awards.Result evaluate(Map<String, ?> inputs, Map<String, Long> consumed, long spent) {
        return allocate(inputs, consumed, spent, Long.MAX_VALUE);
    }

    public Awards.Result allocate(Map<String, ?> inputs, Map<String, Long> consumed, long spent, long available) {
        if (amountCurrency != null) {
            if (inputs.get("currency") == null) return new Awards.Result(Map.of(), groups.keySet());
            if (!amountCurrency.equals(inputs.get("currency"))) return new Awards.Result(Map.of(), java.util.Set.of());
        }
        if (waitingHours > 0) {
            var hours = inputs.get("membershipHours");
            if (hours == null) return new Awards.Result(Map.of(), groups.keySet());
            if (!(hours instanceof Number)) throw new IllegalArgumentException("invalid membershipHours");
            if (new BigDecimal(hours.toString()).compareTo(BigDecimal.valueOf(waitingHours)) < 0)
                return new Awards.Result(Map.of(), java.util.Set.of());
        }
        var values = new HashMap<String, Object>(inputs);
        var types = new HashMap<>(FIELDS);
        if (module != null) types.put("moduleGroup", TEXT);
        for (Fact fact : facts) {
            if (fact.expression != null) {
                values.put(fact.name, Expression.compile(fact.expression, types, fact.type, maxTokens).evaluate(values));
            }
            types.put(fact.name, fact.type);
        }
        Object eligible = Expression.compile(eligibleWhen, types, BOOLEAN, maxTokens).evaluate(values);
        List<Awards.Candidate> candidates = new ArrayList<>();
        for (Benefit b : benefits) {
            Long quantity = null;
            if (Boolean.FALSE.equals(eligible)) quantity = 0L;
            if (Boolean.TRUE.equals(eligible)) {
                var matches = Expression.compile(b.when, types, BOOLEAN, maxTokens).evaluate(values);
                if (Boolean.FALSE.equals(matches)) quantity = 0L;
                if (Boolean.TRUE.equals(matches)) {
                    var value = (BigDecimal) Expression.compile(b.points, types, NUMBER, maxTokens).evaluate(values);
                    if (value != null) {
                        check(value.signum() >= 0, "negative award");
                        quantity = value.setScale(0, RoundingMode.FLOOR).longValueExact();
                        if (b.cap != null && quantity > b.cap - consumed.getOrDefault(b.key, 0L)
                                || b.maxUses != null && consumed.getOrDefault(b.key + ".uses", 0L) >= b.maxUses)
                            quantity = 0L;
                    }
                }
            }
            candidates.add(new Awards.Candidate(b.key, b.group, b.priority, quantity));
        }
        return Awards.allocate(candidates, groups, limit == null ? available : Math.min(available, Math.max(0, limit - spent)),
                split == Split.PROPORTIONAL, limit != null || available != Long.MAX_VALUE);
    }
}
