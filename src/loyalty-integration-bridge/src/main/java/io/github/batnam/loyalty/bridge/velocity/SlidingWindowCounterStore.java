package io.github.batnam.loyalty.bridge.velocity;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/** One window per Kafka partition, owned by its listener thread. Evict idle customers too. */
final class SlidingWindowCounterStore {

    private record Event(long customerId, String id, Instant at) {}

    private final Map<Long, Set<String>> ids = new HashMap<>();
    private final PriorityQueue<Event> events = new PriorityQueue<>(Comparator.comparing(Event::at));

    /** Return the new count, or zero if this record did not add an event to the window. */
    int recordAndCount(long customerId, String id, Instant eventAt, Duration window, Instant now) {
        Instant cutoff = now.minus(window);
        while (!events.isEmpty() && events.peek().at().isBefore(cutoff)) {
            Event expired = events.remove();
            var customer = ids.get(expired.customerId());
            customer.remove(expired.id());
            if (customer.isEmpty()) ids.remove(expired.customerId());
        }
        if (eventAt.isBefore(cutoff) || eventAt.isAfter(now)) return 0;
        var customer = ids.computeIfAbsent(customerId, ignored -> new HashSet<>());
        if (!customer.add(id)) return 0;
        events.add(new Event(customerId, id, eventAt));
        return customer.size();
    }

    /** An unacknowledged crossing must be retried by the listener. */
    void undo(long customerId, String id, Instant at) {
        events.remove(new Event(customerId, id, at));
        ids.get(customerId).remove(id);
    }
}
