import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.CreateTopicsOptions;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.config.ConfigResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/** Run with the Kafka distribution's client libraries. No migrations or alterations. */
public class Topics {
    static final String EARN = "loyalty.earn.translated.v1";
    private static final List<String> CHANNELS = List.of(
            "loyalty.ingress.card_spend.v1", "loyalty.ingress.card_spend.v1.dlq",
            "loyalty.ingress.payment.v1", "loyalty.ingress.payment.v1.dlq",
            "loyalty.ingress.reversal.v1", "loyalty.ingress.reversal.v1.dlq",
            "loyalty.ingress.term_deposit.v1", "loyalty.ingress.term_deposit.v1.dlq",
            "loyalty.ingress.customer_lifecycle.v1", "loyalty.ingress.customer_lifecycle.v1.dlq",
            "loyalty.ingress.v2", "loyalty.ingress.v2.dlq",
            EARN, "loyalty.payment.reversed.v1", "loyalty.member.lifecycle.v1",
            "loyalty.fraud.alert.v1", "loyalty.fulfillment.resume.v1",
            "loyalty.ledger.v1", "loyalty.member.v1", "loyalty.ledger.cap_released.v1",
            "loyalty.ledger.points_clawed_back.v1", "loyalty.earning.points_earned.v1",
            "loyalty.redemption.completed.v1", "loyalty.redemption.failed.v1",
            "loyalty.campaign.drawing_completed.v1", "loyalty.campaign.winner_selected.v1",
            "loyalty.campaign.drawing_void.v1");

    static List<NewTopic> plan() {
        return CHANNELS.stream().map(name -> {
            boolean translated = EARN.equals(name);
            var settings = translated
                    ? Map.of("min.insync.replicas", "2", "cleanup.policy", "delete", "retention.bytes", "-1",
                            "retention.ms", Long.toString(Duration.ofDays(31).toMillis()))
                    : Map.of("min.insync.replicas", "2");
            return new NewTopic(name, translated ? 12 : 3, (short) 3).configs(settings);
        }).toList();
    }

    static void allowCreation(Collection<String> existing) {
        for (String topic : existing) {
            if (topic.startsWith("loyalty."))
                throw new IllegalStateException("Existing installation, use check and plan migration: " + topic);
        }
    }

    private static void require(Config config, String resource, String key, String expected) {
        var entry = config.get(key);
        if (entry == null || !expected.equals(entry.value()))
            throw new IllegalStateException(resource + " requires " + key + "=" + expected);
    }

    static void check(String name, List<TopicPartitionInfo> partitions, Config config) {
        require(config, name, "min.insync.replicas", "2");
        require(config, name, "unclean.leader.election.enable", "false");
        if (partitions.isEmpty()) throw new IllegalStateException(name + " has no partitions");
        if (EARN.equals(name)) {
            if (partitions.size() != 12) throw new IllegalStateException(name + " requires 12 partitions");
            require(config, name, "cleanup.policy", "delete");
            require(config, name, "retention.bytes", "-1");
            long retention = Long.parseLong(config.get("retention.ms").value());
            if (retention != -1 && retention < Duration.ofDays(30).toMillis())
                throw new IllegalStateException(name + " retention shorter than velocity window");
        }
        for (var part : partitions) {
            if (part.leader() == null || !part.isr().contains(part.leader()) || part.replicas().size() != 3
                    || part.isr().size() != 3 || !part.isr().containsAll(part.replicas())
                    || part.replicas().stream().filter(Node::hasRack).map(Node::rack).distinct().count() != 3)
                throw new IllegalStateException(name + "-" + part.partition() + " requires a leader and three in-sync AZs");
        }
    }

    private static void checkBrokers(Admin admin, Collection<Node> brokers) throws Exception {
        if (brokers.stream().filter(Node::hasRack).map(Node::rack).distinct().count() < 3)
            throw new IllegalStateException("Expected broker metadata from three AZs");
        var ids = brokers.stream().map(n -> new ConfigResource(ConfigResource.Type.BROKER, n.idString())).toList();
        var required = Map.of("default.replication.factor", "3", "offsets.topic.replication.factor", "3",
                "transaction.state.log.replication.factor", "3", "transaction.state.log.min.isr", "2",
                "min.insync.replicas", "2", "unclean.leader.election.enable", "false",
                "auto.create.topics.enable", "false");
        admin.describeConfigs(ids).all().get().forEach((id, config) -> {
            required.forEach((key, value) -> require(config, id.toString(), key, value));
            if (Integer.parseInt(config.get("group.min.session.timeout.ms").value()) > 6000)
                throw new IllegalStateException(id + " rejects 6s consumer sessions");
        });
    }

    private static void verify(Admin admin, Set<String> existing) throws Exception {
        var names = new ArrayList<>(CHANNELS);
        names.add("__consumer_offsets");
        if (existing.contains("__transaction_state")) names.add("__transaction_state");
        var missing = new HashSet<>(names);
        missing.removeAll(existing);
        if (!missing.isEmpty()) throw new IllegalStateException("Missing or inaccessible topics: " + missing);
        var topics = admin.describeTopics(names).allTopicNames().get();
        var ids = names.stream().map(n -> new ConfigResource(ConfigResource.Type.TOPIC, n)).toList();
        var configs = admin.describeConfigs(ids).all().get();
        for (var id : ids) {
            var parts = topics.get(id.name()).partitions();
            check(id.name(), parts, configs.get(id));
            System.out.printf("%s partitions=%d RF=3 minISR=2 ISR=3%n", id.name(), parts.size());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !Set.of("check", "create-new").contains(args[0]) || args[1].isBlank())
            throw new IllegalArgumentException("Usage: Topics check|create-new EXPECTED_KAFKA_CLUSTER_ID");
        var props = new Properties();
        try (var stream = Files.newInputStream(Path.of(System.getenv("KAFKA_COMMAND_CONFIG")))) {
            props.load(stream);
        }
        if (!"SSL".equals(props.getProperty("security.protocol"))
                || !"https".equalsIgnoreCase(props.getProperty("ssl.endpoint.identification.algorithm"))
                || props.getProperty("ssl.keystore.location", "").isBlank())
            throw new IllegalArgumentException("Require mTLS and broker host verification");
        props.setProperty("bootstrap.servers", System.getenv("KAFKA_BOOTSTRAP_SERVERS"));
        try (var admin = Admin.create(props)) {
            var cluster = admin.describeCluster();
            if (!args[1].equals(cluster.clusterId().get())) throw new IllegalStateException("Unexpected Kafka cluster");
            checkBrokers(admin, cluster.nodes().get());
            var all = new ListTopicsOptions().listInternal(true);
            if (args[0].equals("create-new")) {
                allowCreation(admin.listTopics(all).names().get());
                admin.createTopics(plan(), new CreateTopicsOptions().validateOnly(true)).all().get();
                // Resolve the group coordinator so a fresh cluster initializes its own offsets topic.
                admin.listConsumerGroupOffsets("loyalty-earning").partitionsToOffsetAndMetadata().get();
                admin.createTopics(plan()).all().get();
            }
            verify(admin, admin.listTopics(all).names().get());
        }
    }
}
