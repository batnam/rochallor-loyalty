package io.github.batnam.loyalty.earning.policy;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Candidates already reflect individual caps. Only returned grants may consume counters. */
public final class Awards {
    private Awards() {}

    public enum Mode { STACK, BEST_OF, PRIORITY, EXCLUSIVE }
    public record Candidate(String key, String group, int priority, Long points) {}
    public record Result(Map<String, Long> grants, Set<String> waiting) {}

    public static Result allocate(List<Candidate> candidates, Map<String, Mode> groups, long available,
                                  boolean proportional, boolean shared) {
        Map<String, Candidate> winners = new HashMap<>();
        List<Candidate> selected = new ArrayList<>();
        Set<String> waiting = new TreeSet<>();
        for (var c : candidates.stream().sorted(Comparator.comparingInt(Candidate::priority)).toList()) {
            if (c.points == null) {
                waiting.add(c.group);
                continue;
            }
            if (c.points <= 0) continue;
            switch (groups.get(c.group)) {
                case STACK -> selected.add(c);
                case BEST_OF -> winners.merge(c.group, c, (a, b) ->
                        Math.min(a.points, available) >= Math.min(b.points, available) ? a : b);
                case PRIORITY -> winners.putIfAbsent(c.group, c);
                case EXCLUSIVE -> {
                    if (winners.putIfAbsent(c.group, c) != null)
                        throw new IllegalArgumentException("multiple exclusive matches in " + c.group);
                }
            }
        }
        if (shared && !waiting.isEmpty()) return new Result(Map.of(), waiting);
        selected.addAll(winners.values());
        selected.removeIf(c -> waiting.contains(c.group));
        selected.sort(Comparator.comparingInt(Candidate::priority));
        var grants = new LinkedHashMap<String, Long>();
        long total = selected.stream().mapToLong(Candidate::points).reduce(0, Math::addExact);
        if (proportional && total > available) {
            // Stable sort retains the approved priority for equal remainders.
            Map<String, Long> remainder = new HashMap<>();
            long extra = available;
            for (var c : selected) {
                var parts = BigInteger.valueOf(c.points).multiply(BigInteger.valueOf(available))
                        .divideAndRemainder(BigInteger.valueOf(total));
                grants.put(c.key, parts[0].longValueExact());
                remainder.put(c.key, parts[1].longValueExact());
                extra -= parts[0].longValueExact();
            }
            selected.sort(Comparator.<Candidate>comparingLong(c -> remainder.get(c.key)).reversed());
            for (int i = 0; i < extra; i++) grants.merge(selected.get(i).key, 1L, Long::sum);
            grants.values().removeIf(value -> value == 0);
            return new Result(grants, waiting);
        }
        long remaining = available;
        for (var candidate : selected) {
            if (remaining <= 0) break;
            long points = Math.min(remaining, candidate.points);
            grants.put(candidate.key, points);
            remaining -= points;
        }
        return new Result(grants, waiting);
    }
}
