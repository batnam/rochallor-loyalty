import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartitionInfo;

import java.util.List;
import java.util.stream.IntStream;

/** Offline test using the same Kafka client classes as the operator command. */
public class TopicsTest {
    static void reject(Runnable action) {
        try {
            action.run();
            throw new AssertionError("unsafe topology was accepted");
        } catch (IllegalStateException expected) {}
    }

    static List<TopicPartitionInfo> partitions(int count, int replicas, int isr, int zones) {
        var nodes = IntStream.range(0, replicas).mapToObj(i -> new Node(i, "host", 9094, "az" + i % zones)).toList();
        return IntStream.range(0, count).mapToObj(i ->
                new TopicPartitionInfo(i, nodes.getFirst(), nodes, nodes.subList(0, isr))).toList();
    }

    static Config config(int min, String retention) {
        return new Config(List.of(new ConfigEntry("min.insync.replicas", Integer.toString(min)),
                new ConfigEntry("unclean.leader.election.enable", "false"),
                new ConfigEntry("cleanup.policy", "delete"), new ConfigEntry("retention.bytes", "-1"),
                new ConfigEntry("retention.ms", retention)));
    }

    public static void main(String[] args) {
        var healthy = partitions(12, 3, 3, 3);
        var good = config(2, "2678400000");
        String earn = Topics.EARN;
        Topics.check(earn, healthy, good);
        Topics.check("__consumer_offsets", partitions(50, 3, 3, 3), good);
        reject(() -> Topics.check(earn, partitions(1, 3, 3, 3), good));
        reject(() -> Topics.check(earn, partitions(12, 3, 2, 3), good));
        reject(() -> Topics.check(earn, partitions(12, 3, 3, 2), good));
        reject(() -> Topics.check("__consumer_offsets", partitions(50, 1, 1, 1), good));
        reject(() -> Topics.check(earn, healthy, config(1, "2678400000")));
        reject(() -> Topics.check(earn, healthy, config(2, "86400000")));
        reject(() -> Topics.check(earn, List.of(), good));
        reject(() -> Topics.allowCreation(List.of("loyalty.ledger.v1")));
        Topics.allowCreation(List.of("__consumer_offsets"));
        for (var topic : Topics.plan()) {
            if (topic.replicationFactor() != 3 || !"2".equals(topic.configs().get("min.insync.replicas")))
                throw new AssertionError(topic.name());
            if (topic.name().equals(earn) && topic.numPartitions() != 12) throw new AssertionError(earn);
        }
    }
}
