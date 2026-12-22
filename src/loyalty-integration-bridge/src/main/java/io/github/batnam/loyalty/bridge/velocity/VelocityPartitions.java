package io.github.batnam.loyalty.bridge.velocity;

import io.github.batnam.loyalty.bridge.config.VelocityProperties;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Rebuild only the assigned velocity windows, without rewinding the group's committed offsets. */
@Component
public class VelocityPartitions implements ConsumerAwareRebalanceListener {
    private static final Logger log = LoggerFactory.getLogger(VelocityPartitions.class);

    record Partition(long resumeOffset, SlidingWindowCounterStore window) {}

    private final VelocityProperties cfg;
    private final Map<TopicPartition, Partition> assigned = new ConcurrentHashMap<>();

    public VelocityPartitions(VelocityProperties cfg) {
        this.cfg = cfg;
    }

    @Override
    public void onPartitionsAssigned(Consumer<?, ?> consumer, Collection<TopicPartition> partitions) {
        if (!cfg.enabled() || partitions.isEmpty()) return;
        long cutoff = Instant.now().minus(Duration.ofDays(cfg.windowDays())).toEpochMilli();
        Map<TopicPartition, Long> timestamps = new HashMap<>();
        for (var tp : partitions) timestamps.put(tp, cutoff);
        var starts = consumer.offsetsForTimes(timestamps);
        var earliest = consumer.beginningOffsets(partitions);
        for (var tp : partitions) {
            long resume = consumer.position(tp);
            var start = starts.get(tp);
            if (earliest.get(tp) > 0 && (start == null || start.offset() == earliest.get(tp))) {
                log.warn("Velocity history may be incomplete for {}. Check topic retention against {} days",
                        tp, cfg.windowDays());
            }
            if (start != null && start.offset() < resume) consumer.seek(tp, start.offset());
            assigned.put(tp, new Partition(resume, new SlidingWindowCounterStore()));
        }
    }

    @Override
    public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
        partitions.forEach(assigned::remove);
    }

    Partition get(TopicPartition tp) {
        return assigned.get(tp);
    }
}
