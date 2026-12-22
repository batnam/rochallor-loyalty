package io.github.batnam.loyalty.earning;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import io.github.batnam.loyalty.earning.caps.CapRepository;
import io.github.batnam.loyalty.earning.consume.EarnEvent;
import io.github.batnam.loyalty.earning.dsl.RuleDsl;
import io.github.batnam.loyalty.earning.engine.IdempotencyRepository;
import io.github.batnam.loyalty.earning.engine.RuleEngine;
import io.github.batnam.loyalty.earning.ledger.LedgerClient;
import io.github.batnam.loyalty.earning.member.MemberRef;
import io.github.batnam.loyalty.earning.outbox.OutboxEntry;
import io.github.batnam.loyalty.earning.outbox.OutboxRepository;
import io.github.batnam.loyalty.earning.replay.EarnEventLogRepository;
import io.github.batnam.loyalty.earning.source.EarnSourceRegistry;
import io.github.batnam.loyalty.earning.source.EarnSourceRepository;
import io.github.batnam.loyalty.earning.source.EarningRule;
import io.github.batnam.loyalty.earning.source.RuleRepository;
import io.github.batnam.loyalty.earning.source.RuleStatus;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.web.client.RestClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.testcontainers.DockerClientFactory.instance;

/**
 * End-to-end loyalty-earning test against real Postgres + Kafka (Testcontainers) with loyalty-core's
 * Ledger API + member lookup stubbed by WireMock. Exercises the Rule Engine write path (DSL → cap →
 * ledger → outbox), idempotent replay, multi-rule sum, cap exhaustion, the atomic conditional cap
 * decrement, rule CRUD + DSL validation over REST, the Kafka consumer end-to-end, and side-effect-free
 * dry-run. Skipped when Docker is absent (mirrors loyalty-core's IT).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class EarningIntegrationTest {

    private static final long PROGRAM = 1L;
    private static final long MEMBER = 1000L;
    private static final long CUSTOMER = 999L;
    private static final MemberRef MEMBER_REF = new MemberRef(MEMBER, PROGRAM, "ACTIVE", java.math.BigDecimal.ONE);

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @Container
    static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    static final WireMockServer CORE = new WireMockServer(options().dynamicPort());

    static {
        CORE.start();   // before @DynamicPropertySource so earning.core.base-url can resolve
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("earning.session-timeout-ms", () -> 6000);
        registry.add("earning.heartbeat-interval-ms", () -> 1500);
        registry.add("earning.outbox.relay-batch-size", () -> 400);
        registry.add("earning.core.base-url", CORE::baseUrl);
        registry.add("bank.id", () -> "lab");
        registry.add("bank.modules.key", () -> "module-test");
        registry.add("bank.policy.campaigns.98.locked-fields.lookbackHours", () -> "0");
        registry.add("bank.policy.programs.2.locked-fields.restoreCap", () -> "false");
        registry.add("bank.policy.sources.live.fields.funds", () -> "NUMBER");
        registry.add("bank.policy.sources.live.units.funds", () -> "VND");
        registry.add("bank.policy.sources.live.fields.rating", () -> "NUMBER");
        registry.add("bank.policy.sources.live.programs", () -> "2");
        registry.add("bank.policy.sources.live.service-key", () -> "feed-test");
        registry.add("bank.policy.sources.live.url", () -> CORE.baseUrl() + "/rating");
        registry.add("bank.policy.sources.live.timeout-millis", () -> 500);
        registry.add("bank.policy.bank.max-tokens", () -> 160);
        registry.add("bank.policy.bank.lookback-hours", () -> 48);
        registry.add("bank.policy.bank.rejoin-hours", () -> 12);
        registry.add("bank.policy.programs.1.rejoin-hours", () -> 0);
        registry.add("bank.policy.programs.1.lookback-hours", () -> 24);
        registry.add("bank.policy.programs.3.max-points", () -> 9000);
        registry.add("bank.policy.campaigns.80.max-points", () -> 5000);
        registry.add("bank.policy.campaigns.80.mandatory-from", () -> "2026-05-30T10:00:00Z");
        registry.add("bank.policy.programs.4.single-approval-amount", () -> 499);
        registry.add("bank.policy.valuation.currency", () -> "VND");
        registry.add("bank.policy.valuation.amount-per-point", () -> 5);
        registry.add("bank.policy.sources.scores.fields.rating", () -> "NUMBER");
        registry.add("bank.policy.sources.scores.fields.alternative", () -> "NUMBER");
        registry.add("earning.recovery.warning-count", () -> 1);
        registry.add("bank.policy.sources.scores.programs", () -> "1");
        registry.add("bank.policy.sources.scores.service-key", () -> "test-fixture-key");
        registry.add("bank.policy.sources.verified.fields.rating", () -> "NUMBER");
        registry.add("bank.policy.sources.verified.programs", () -> "1");
        registry.add("bank.policy.sources.verified.service-key", () -> "verified-test");
        registry.add("bank.policy.sources.verified.require-reference", () -> true);
        registry.add("bank.policy.sources.verified.url", () -> CORE.baseUrl() + "/verified");
    }

    @BeforeAll
    static void requireDocker() {
        assumeTrue(instance().isDockerAvailable(), "Docker not available — skipping Testcontainers IT");
    }

    @Autowired RuleEngine engine;
    @Autowired io.github.batnam.loyalty.earning.policy.PolicyDelivery delivery;
    @MockitoSpyBean LedgerClient ledger;
    @Autowired EarnSourceRegistry registry;
    @Autowired EarnSourceRepository earnSources;
    @Autowired RuleRepository ruleRepo;
    @Autowired OutboxRepository outbox;
    @Autowired IdempotencyRepository idempotency;
    @Autowired CapRepository caps;
    @Autowired EarnEventLogRepository replayStore;
    @Autowired KafkaTemplate<String, String> template;
    @Autowired ObjectMapper mapper;
    @Autowired Environment env;
    @Autowired io.github.batnam.loyalty.earning.caps.CapService capService;
    @Autowired io.github.batnam.loyalty.earning.caps.CapPurgeJob capPurgeJob;
    @Autowired javax.sql.DataSource dataSource;

    private RestClient http;

    /** POST {@code body} as JSON; return [status, responseBody] without throwing on 4xx/5xx. */
    private int[] statusOf(String uri, Object body, StringBuilder out) {
        return http.post().uri(uri)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(body).exchange((request, response) -> {
            out.append(new String(response.getBody().readAllBytes()));
            return new int[]{response.getStatusCode().value()};
        });
    }

    private static final String RATE_RULE = """
        {"dslVersion":1,"earnSource":"CARD_SPEND",
         "rows":[{"when":{"amount":"*"},"earn":{"type":"RATE","perAmount":10000,"points":1}}]}""";

    @BeforeEach
    void setUp() {
        // Isolation: engine.process commits, so clear mutable state between tests (audit log is
        // insert-only and accumulates; earn_source is seeded — both left intact).
        outbox.deleteAll();
        idempotency.deleteAll();
        caps.deleteAll();
        replayStore.deleteAll();
        ruleRepo.deleteAll();
        // earn_source_cap is seeded empty; clear any row a prior test inserted so caps stay opt-in.
        try (java.sql.Connection c = dataSource.getConnection();
             var st = c.createStatement()) {
            st.executeUpdate("DELETE FROM earn_source_cap");
            st.executeUpdate("DELETE FROM cap_history");
            st.executeUpdate("DELETE FROM policy_fact");
        } catch (java.sql.SQLException e) {
            throw new RuntimeException(e);
        }

        http = RestClient.create("http://localhost:" + env.getProperty("local.server.port"));

        CORE.resetAll();
        CORE.stubFor(get(urlPathEqualTo("/members/lookup"))
                .withQueryParam("customerId", equalTo(String.valueOf(CUSTOMER)))
                .willReturn(okJson("""
                    {"memberId":%d,"programId":%d,"status":"ACTIVE"}""".formatted(MEMBER, PROGRAM))));
        CORE.stubFor(get(urlPathEqualTo("/members/lookup"))
                .withQueryParam("customerId", equalTo("12345"))   // an unknown customer
                .willReturn(aResponse().withStatus(404)));
        CORE.stubFor(post(urlEqualTo("/ledger/earn-events/no-targets")).willReturn(aResponse().withStatus(200)));
        CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).willReturn(okJson("[]")));
        CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).withRequestBody(matchingJsonPath("$.grants[0]"))
                .willReturn(okJson("[{\"entryId\":777}]")));
        CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).withRequestBody(matchingJsonPath("$.grants[1]"))
                .willReturn(okJson("[{\"entryId\":777},{\"entryId\":778}]")));
    }

    @Autowired io.github.batnam.loyalty.earning.member.MemberResolver resolver;
    @Autowired io.github.batnam.loyalty.earning.config.EarningProperties props;

    @Test
    void capacitySettingsReachTheConsumerAndOutbox(
            @Autowired org.springframework.kafka.core.ConsumerFactory<String, String> factory) {
        assertThat(factory.getConfigurationProperties())
                .containsEntry("session.timeout.ms", 6000)
                .containsEntry("heartbeat.interval.ms", 1500)
                .containsEntry("group.id", "loyalty-earning")
                .containsEntry("enable.auto.commit", false);
        assertThat(props.outbox().relayBatchSize()).isEqualTo(400);
    }

    @Test
    void replayOnlyRetriesDelayedProgramEvenWhenTheCustomerLaterJoinsAnother() throws Exception {
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        long rule = activeRule(RATE_RULE);
        String event = mapper.writeValueAsString(cardSpend("multiprogram", 25000));
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("""
                [{"memberId":41,"programId":1,"status":"ACTIVE"},{"memberId":42,"programId":2,"status":"ACTIVE"}]
                """)));
        CORE.stubFor(post(urlEqualTo("/ledger/earn-events"))
                .withRequestBody(matchingJsonPath("$.programId", equalTo("2"))).willReturn(aResponse().withStatus(503)));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.onEarnEvent(event))
                .isInstanceOf(org.springframework.web.client.RestClientException.class);
        var targets = idempotency.findByEventIdOrderByProgramId("multiprogram");
        assertThat(targets).hasSize(2);
        assertThat(targets.getFirst().getPendingRequest()).isNull();
        assertThat(targets.getFirst().getRuleVersions()).contains("\"" + rule + "\":1");
        assertThat(targets.getLast().getPendingRequest()).contains("\"targetPrograms\":[1,2]");
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(aResponse().withStatus(503)));
        CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).willReturn(okJson("[]")));
        listener.onEarnEvent(event);
        listener.onEarnEvent(event);
        assertThat(idempotency.findAll()).hasSize(2).allMatch(row -> row.getPendingRequest() == null);
        assertThat(postedGrants()).isEqualTo(1);
        assertThat(replayStore.count()).isOne();
    }

    @Test
    void unicodeEventIdsSurviveCoreDeliveryAndReplayWithOrWithoutTargets() throws Exception {
        activeRule(RATE_RULE);
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        for (boolean eligible : List.of(true, false)) {
            String id = "review-ĐàNẵng-" + eligible;
            String body = mapper.writeValueAsString(cardSpend(id, 25000));
            CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson(eligible
                    ? "[{\"memberId\":41,\"programId\":1,\"status\":\"ACTIVE\"}]" : "[]")));
            listener.onEarnEvent(body);
            listener.onEarnEvent(body);
            String path = eligible ? "/ledger/earn-events" : "/ledger/earn-events/no-targets";
            CORE.verify(1, postRequestedFor(urlEqualTo(path)).withRequestBody(matchingJsonPath("$.eventId", equalTo(id))));
        }
        assertThat(postedGrants()).isOne();
    }

    @Test
    void failedLookupCanRetryButEmptyTargetDecisionIsFinal() throws Exception {
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        String event = mapper.writeValueAsString(cardSpend("empty", 100));
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(aResponse().withStatus(503)));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.onEarnEvent(event))
                .isInstanceOf(org.springframework.web.client.RestClientException.class);
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("[]")));
        listener.onEarnEvent(event);
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("""
                [{"memberId":43,"programId":3,"status":"ACTIVE"}]
                """)));
        listener.onEarnEvent(event);
        assertThat(idempotency.count()).isZero();
        assertThat(replayStore.resolution("empty")).isEqualTo("NO_ELIGIBLE_MEMBERS");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                listener.onEarnEvent(mapper.writeValueAsString(cardSpend("empty", 101))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failedResolutionIsRetriedAndGapsGoToReviewBeforeCaps() throws Exception {
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(aResponse().withStatus(409)
                .withBody("{\"code\":\"MEMBERSHIP_HISTORY_UNKNOWN\"}")));
        listener.onEarnEvent(mapper.writeValueAsString(cardSpend("historical", 100)));
        assertThat(replayStore.resolution("historical")).isEqualTo("MEMBERSHIP_HISTORY_UNKNOWN");
        String tooLong = "x".repeat(320);
        listener.onEarnEvent(mapper.writeValueAsString(cardSpend(tooLong, 100)));
        assertThat(replayStore.resolution(tooLong)).isEqualTo("INVALID_EVENT_ID");
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(aResponse().withStatus(503)));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                listener.onEarnEvent(mapper.writeValueAsString(cardSpend("transient", 100))))
                .isInstanceOf(org.springframework.web.client.RestClientException.class);
        try (var connection = dataSource.getConnection(); var sql = connection.createStatement()) {
            sql.execute("update earn_event_log set next_resolution=now()");
        }
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("[]")));
        listener.retryUnresolved();
        assertThat(replayStore.resolution("transient")).isEqualTo("NO_ELIGIBLE_MEMBERS");
        assertThat(caps.count()).isZero();
    }

    @Test
    void corruptSecondProgramCannotRollBackFirstProgramOrChangeFrozenRules() throws Exception {
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        activeRule(RATE_RULE);
        try (var connection = dataSource.getConnection(); var sql = connection.createStatement()) {
            sql.execute("""
                    insert into earning_rule(program_id,earn_source_id,dsl_json,status)
                    select 2,earn_source_id,'{"hitPolicy":"CORRUPT"}'::jsonb,'ACTIVE' from earning_rule
                    """);
        }
        String event = mapper.writeValueAsString(cardSpend("independent", 25000));
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("""
                [{"memberId":41,"programId":1,"status":"ACTIVE"},{"memberId":42,"programId":2,"status":"ACTIVE"}]
                """)));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.onEarnEvent(event))
                .isInstanceOf(IllegalStateException.class);
        assertThat(replayStore.resolution("independent")).isEqualTo("PLANNED");
        assertThat(idempotency.findAll()).singleElement().matches(k -> k.getProgramId() == 1
                && k.getPendingRequest() == null);
        ruleRepo.deleteAll();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.onEarnEvent(event))
                .isInstanceOf(IllegalStateException.class);
        assertThat(postedGrants()).isOne();
    }

    // --- helpers -------------------------------------------------------------

    private long cardSpendSourceId() {
        return earnSources.findByEarnSourceCode("CARD_SPEND").orElseThrow().getEarnSourceId();
    }

    private long activeRule(String dslJson) {
        try {
            EarningRule r = registry.createRule("op", PROGRAM, cardSpendSourceId(),
                    mapper.readTree(dslJson), null, null, null);
            registry.transitionStatus("supervisor", r.getRuleId(), RuleStatus.ACTIVE, "BEP-APV-1");
            return r.getRuleId();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private EarnEvent cardSpend(String eventId, int amount) {
        return new EarnEvent(eventId, "loyalty.earn.translated.v1", Instant.parse("2026-05-30T10:00:00Z"),
                1, CUSTOMER, "CARD_SPEND", Map.of("amount", amount, "currency", "USD"));
    }

    private int postedGrants() {
        int count = 0;
        for (var request : CORE.findAll(postRequestedFor(urlEqualTo("/ledger/earn-events")))) {
            try {
                count += mapper.readTree(request.getBodyAsString()).required("grants").size();
            } catch (java.io.IOException ex) {
                throw new AssertionError(ex);
            }
        }
        return count;
    }

    /** Insert (replacing any prior) a Source-Aggregate Cap row for CARD_SPEND (V3 earn_source_cap). */
    private void seedSourceCap(Long dailyCap, Long monthlyCap, Long lifetimeCap) {
        try (java.sql.Connection c = dataSource.getConnection()) {
            try (var del = c.prepareStatement(
                    "DELETE FROM earn_source_cap WHERE program_id = ? AND earn_source_code = ?")) {
                del.setLong(1, PROGRAM);
                del.setString(2, "CARD_SPEND");
                del.executeUpdate();
            }
            try (var ins = c.prepareStatement(
                    "INSERT INTO earn_source_cap (program_id, earn_source_code, daily_cap, monthly_cap, lifetime_cap) "
                            + "VALUES (?, ?, ?, ?, ?)")) {
                ins.setLong(1, PROGRAM);
                ins.setString(2, "CARD_SPEND");
                if (dailyCap == null) ins.setNull(3, java.sql.Types.BIGINT); else ins.setLong(3, dailyCap);
                if (monthlyCap == null) ins.setNull(4, java.sql.Types.BIGINT); else ins.setLong(4, monthlyCap);
                if (lifetimeCap == null) ins.setNull(5, java.sql.Types.BIGINT); else ins.setLong(5, lifetimeCap);
                ins.executeUpdate();
            }
        } catch (java.sql.SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private JsonNode pointsEarnedOutbox() throws Exception {
        OutboxEntry row = outbox.findAll().stream()
                .filter(o -> o.getEventType().equals("PointsEarned"))
                .findFirst().orElseThrow(() -> new AssertionError("no PointsEarned outbox row"));
        return mapper.readTree(row.getPayload());
    }

    // --- tests ---------------------------------------------------------------

    @Test
    void engineEarnWritesLedgerEntryAndEnqueuesPointsEarned() throws Exception {
        activeRule(RATE_RULE);

        engine.process(cardSpend("evt-earn-1", 25000), MEMBER_REF);

        assertThat(postedGrants()).isEqualTo(1);
        assertThat(CORE.findAll(postRequestedFor(urlEqualTo("/ledger/earn-events"))).get(0).getBodyAsString())
                .contains("\"redeemableDelta\":2").contains("\"sourceRef\":\"evt-earn-1:");
        JsonNode evt = pointsEarnedOutbox();
        assertThat(evt.path("memberId").asLong()).isEqualTo(MEMBER);
        assertThat(evt.path("totalRedeemableDelta").asLong()).isEqualTo(2);
        assertThat(idempotency.findByEventIdOrderByProgramId("evt-earn-1")).hasSize(1);
    }

    @Test
    void interruptedReceiptRetainsOriginalGrantsAndCapAcrossRetry() {
        activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND",
             "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":2}}],
             "caps":{"perMemberPerDay":2}}""");
        var event = cardSpend("interrupted", 1);
        var lost = CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).willReturn(aResponse().withStatus(503)));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.process(event, MEMBER_REF))
                .isInstanceOf(org.springframework.web.client.RestClientException.class);
        CORE.removeStub(lost);
        assertThat(engine.process(cardSpend("next", 1), MEMBER_REF).entryIds()).isEmpty();
        assertThat(engine.process(event, MEMBER_REF).totalRedeemableDelta()).isEqualTo(2);
        assertThat(engine.process(event, MEMBER_REF).replayed()).isTrue();
        assertThat(outbox.count()).isOne();
    }

    @Test
    void replayShortCircuitsAndCallsLedgerOnce() {
        activeRule(RATE_RULE);
        engine.process(cardSpend("evt-dup", 25000), MEMBER_REF);
        var replay = engine.process(cardSpend("evt-dup", 25000), MEMBER_REF);

        assertThat(replay.replayed()).isTrue();
        assertThat(postedGrants()).isEqualTo(1);
    }

    @Test
    void everyMatchingRuleFiresItsOwnLedgerEntry() throws Exception {
        activeRule(RATE_RULE);                                                    // 2 pts
        activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND",
             "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":50}}]}""");   // 50 pts

        engine.process(cardSpend("evt-multi", 25000), MEMBER_REF);

        assertThat(CORE.findAll(postRequestedFor(urlEqualTo("/ledger/earn-events")))).hasSize(1);
        assertThat(postedGrants()).isEqualTo(2);
        assertThat(pointsEarnedOutbox().path("totalRedeemableDelta").asLong()).isEqualTo(52);
    }

    @Test
    void capExhaustionDropsTheSecondEvent() {
        // perMemberPerDay = 2, FIXED 2 -> first event consumes the whole day; second is dropped.
        activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND",
             "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":2}}],
             "caps":{"perMemberPerDay":2}}""");

        engine.process(cardSpend("evt-cap-a", 1), MEMBER_REF);
        engine.process(cardSpend("evt-cap-b", 1), MEMBER_REF);

        assertThat(postedGrants()).isEqualTo(1);   // second fire dropped by the cap
    }

    @Test
    @Transactional
    void capServiceConditionalDecrementIsAtomic() {
        RuleDsl.Caps fivePerDay = new RuleDsl.Caps(null, 5, null, null);
        Instant now = Instant.parse("2026-05-30T10:00:00Z");

        assertThat(capService.tryConsume(PROGRAM, 1L, MEMBER, fivePerDay, 3, now)).isTrue();   // 5 - 3 = 2
        assertThat(capService.tryConsume(PROGRAM, 1L, MEMBER, fivePerDay, 3, now)).isFalse();  // 2 < 3 -> exhausted
        assertThat(capService.tryConsume(PROGRAM, 1L, MEMBER, fivePerDay, 2, now)).isTrue();   // 2 - 2 = 0
    }

    @Test
    void createRuleRejectsInvalidDslAndAcceptsValid() {
        Map<String, Object> bad = Map.of("earnSourceId", cardSpendSourceId(),
                "dslJson", Map.of("dslVersion", 1, "earnSource", "CARD_SPEND"));   // missing rows
        StringBuilder badBody = new StringBuilder();
        assertThat(statusOf("/programs/1/rules", bad, badBody)[0]).isEqualTo(400);
        assertThat(badBody.toString()).contains("DSL_INVALID");

        Map<String, Object> good = Map.of("earnSourceId", cardSpendSourceId(),
                "dslJson", Map.of("dslVersion", 1, "earnSource", "CARD_SPEND",
                        "rows", List.of(Map.of("when", Map.of("amount", "*"),
                                "earn", Map.of("type", "FIXED", "points", 5)))));
        StringBuilder goodBody = new StringBuilder();
        assertThat(statusOf("/programs/1/rules", good, goodBody)[0]).isEqualTo(201);
        assertThat(goodBody.toString()).contains("\"status\":\"DRAFT\"");
    }

    @Test
    void overflowingCapCannotBeSavedOrActivatedFromAnOldDraft() throws Exception {
        var rule = mapper.readTree("""
                {"dslVersion":1,"earnSource":"CARD_SPEND",
                 "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":50}}],
                 "caps":{"perEventMax":2147483648}}""");
        var source = cardSpendSourceId();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                registry.createRule("maker", PROGRAM, source, rule, null, null, null))
                .hasMessageContaining("perEventMax");
        assertThat(ruleRepo.count()).isZero();

        var old = ruleRepo.save(EarningRule.draft(PROGRAM, source, rule.toString(), null, null, null));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                registry.transitionStatus("checker", old.getRuleId(), RuleStatus.ACTIVE, "approved"))
                .hasMessageContaining("perEventMax");
        assertThat(ruleRepo.findById(old.getRuleId()).orElseThrow().getStatus()).isEqualTo(RuleStatus.DRAFT);
    }

    @Test
    void dryRunReplaysWindowWithNoSideEffects() {
        long ruleId = activeRule(RATE_RULE);
        Instant t = Instant.parse("2026-05-30T09:00:00Z");
        // Seed the replay store directly (as the consumer would have). save() is auto-transactional.
        replayStore.save(io.github.batnam.loyalty.earning.replay.EarnEventLog.of("replay-1", "CARD_SPEND", CUSTOMER, "{\"amount\":30000}", t));   // -> 3
        replayStore.save(io.github.batnam.loyalty.earning.replay.EarnEventLog.of("replay-2", "CARD_SPEND", CUSTOMER, "{\"amount\":20000}", t));   // -> 2

        Map<String, Object> body = Map.of("from", "2026-05-30T00:00:00Z", "to", "2026-05-30T23:59:59Z");
        StringBuilder report = new StringBuilder();
        assertThat(statusOf("/programs/1/rules/" + ruleId + "/dry-run", body, report)[0]).isEqualTo(200);

        assertThat(report.toString()).contains("\"matchedEvents\":2").contains("\"totalRedeemable\":5");
        assertThat(CORE.findAll(postRequestedFor(urlEqualTo("/ledger/earn-events")))).isEmpty();
        assertThat(caps.count()).isZero();                        // no cap_counter decrement/creation
    }

    @Test
    void earnEventEndToEndViaKafka() throws Exception {
        activeRule(RATE_RULE);
        String message = mapper.writeValueAsString(cardSpend("evt-kafka-1", 25000));

        template.send("loyalty.earn.translated.v1", String.valueOf(CUSTOMER), message);

        JsonNode evt = awaitEvent("loyalty.earning.points_earned.v1", "evt-kafka-1");
        assertThat(evt.path("eventType").asText()).isEqualTo("PointsEarned");
        assertThat(evt.path("memberId").asLong()).isEqualTo(MEMBER);
        assertThat(evt.path("totalRedeemableDelta").asLong()).isEqualTo(2);
    }

    @Test
    void sourceAggregateCapClampsTotalAcrossRulesForTheSource() throws Exception {
        // CAP-005: two ACTIVE rules for CARD_SPEND each award FIXED 10 (qualifying=redeemable=10),
        // so capPoints per fire = 10, total demand = 20. A program-level source daily cap of 15
        // must clamp the AGGREGATE to 15: first fire takes 10, the second is partial-granted 5.
        seedSourceCap(15L, null, null);
        activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND",
             "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":10}}]}""");
        activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND",
             "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":10}}]}""");

        engine.process(cardSpend("evt-srccap-1", 1), MEMBER_REF);

        // Both rules fire (each granted > 0), but the source cap drops the over-the-cap portion:
        // 10 (first rule, full) + 5 (second rule, scaled down) = 15.
        assertThat(CORE.findAll(postRequestedFor(urlEqualTo("/ledger/earn-events")))).hasSize(1);
        assertThat(postedGrants()).isEqualTo(2);
        assertThat(pointsEarnedOutbox().path("totalRedeemableDelta").asLong()).isEqualTo(15);
    }

    @Test
    void partialSourceGrantOnlyConsumesAwardedPointsFromMonthlyRuleCap() {
        seedSourceCap(30L, null, null);
        activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND",
             "rows":[{"when":{"amount":"*"},"earn":{"type":"RATE","perAmount":1,"points":1}}],
             "caps":{"perMemberPerMonth":100}}""");
        assertThat(engine.process(cardSpend("partial-1", 100), MEMBER_REF).totalRedeemableDelta()).isEqualTo(30);
        EarnEvent tomorrow = new EarnEvent("partial-2", "loyalty.earn.translated.v1",
                Instant.parse("2026-05-31T10:00:00Z"), 1, CUSTOMER, "CARD_SPEND",
                Map.of("amount", 30, "currency", "USD"));
        assertThat(engine.process(tomorrow, MEMBER_REF).totalRedeemableDelta()).isEqualTo(30);
    }

    @Test
    void monthlyCapExhaustionDropsTheOverflowingEvent() {
        // CAP-003 (perMemberPerMonth): monthly cap = 5, FIXED 3. Both events fall in the same UTC month
        // (cardSpend fires at 2026-05-30T10:00Z), so they share the MONTH:2026-05 counter. First fire
        // consumes 3 (5→2); the second demands 3 but only 2 remain — the per-rule cap drops the whole fire.
        activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND",
             "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":3}}],
             "caps":{"perMemberPerMonth":5}}""");

        engine.process(cardSpend("evt-mcap-a", 1), MEMBER_REF);
        engine.process(cardSpend("evt-mcap-b", 1), MEMBER_REF);

        assertThat(postedGrants()).isEqualTo(1);   // second fire dropped by the monthly cap
    }

    @Test
    void lifetimeCapHoldsAcrossEventsAndSurvivesPurge() {
        // CAP-004 / CAP-008 (perMemberPerRule): a one-time lifetime cap = 1, FIXED 1. The first matching
        // event awards once; every later matching event is dropped — the LIFE window never refills.
        long ruleId = activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND",
             "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":1}}],
             "caps":{"perMemberPerRule":1}}""");

        engine.process(cardSpend("evt-lcap-a", 1), MEMBER_REF);
        engine.process(cardSpend("evt-lcap-b", 1), MEMBER_REF);
        engine.process(cardSpend("evt-lcap-c", 1), MEMBER_REF);

        assertThat(postedGrants()).isEqualTo(1);   // only the first fire is ever awarded

        // The LIFE counter row exists (window_key "LIFE", expires_at NULL) and must NOT be purged: the
        // nightly purge only removes rows with a non-NULL expires_at in the past.
        long lifeRows = lifeCounterRows(ruleId);
        assertThat(lifeRows).isEqualTo(1);
        capPurgeJob.purge();                              // run the real nightly purge (its own @Transactional)
        assertThat(lifeCounterRows(ruleId)).isEqualTo(1);   // lifetime row (expires_at NULL) survives the purge
    }

    /** Count cap_counter LIFE rows for this rule+member (used to assert lifetime counters are never purged). */
    private long lifeCounterRows(long ruleId) {
        try (java.sql.Connection c = dataSource.getConnection();
             var ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM cap_counter WHERE program_id = ? AND rule_id = ? "
                             + "AND member_id = ? AND window_key = 'LIFE' AND expires_at IS NULL")) {
            ps.setLong(1, PROGRAM);
            ps.setLong(2, ruleId);
            ps.setLong(3, MEMBER);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (java.sql.SQLException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void tierEarnMultiplierMultipliesAwardedPoints() throws Exception {
        // RULE-006 / Gap 5B: a tierMultiplier:true rule multiplies the base award by the member's
        // tier earnMultiplier (here 2.0, surfaced by core's /members/lookup → MemberRef.earnMultiplier).
        MemberRef tierMember = new MemberRef(MEMBER, PROGRAM, "ACTIVE", new java.math.BigDecimal("2.0"));
        activeRule("""
            {"dslVersion":1,"earnSource":"CARD_SPEND","tierMultiplier":true,
             "rows":[{"when":{"amount":"*"},"earn":{"type":"FIXED","points":10}}]}""");

        engine.process(cardSpend("evt-tier-1", 1), tierMember);

        // base 10 × tier multiplier 2.0 = 20.
        assertThat(postedGrants()).isEqualTo(1);
        assertThat(CORE.findAll(postRequestedFor(urlEqualTo("/ledger/earn-events"))).get(0).getBodyAsString())
                .contains("\"redeemableDelta\":20");
        assertThat(pointsEarnedOutbox().path("totalRedeemableDelta").asLong()).isEqualTo(20);
    }

    private JsonNode awaitEvent(String topic, String marker) throws Exception {
        try (Consumer<String, String> consumer = newConsumer(topic)) {
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> r : records) {
                    if (r.value() != null && r.value().contains(marker)) {
                        return mapper.readTree(r.value());
                    }
                }
            }
        }
        throw new AssertionError("no event containing '" + marker + "' on " + topic);
    }

    private Consumer<String, String> newConsumer(String topic) {
        Map<String, Object> props =
                KafkaTestUtils.consumerProps(KAFKA.getBootstrapServers(), "it-" + topic, "true");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<>(
                props, new StringDeserializer(), new StringDeserializer()).createConsumer();
        consumer.subscribe(List.of(topic));
        return consumer;
    }

    @Test
    void approvedPolicyRetainsHistoricRatesAndSpentPointsAcrossRevisions() throws Exception {
        long source = cardSpendSourceId();
        var v1 = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","window":"DAY","limit":1000,
                 "groups":{"base":"STACK"},"benefits":[
                 {"key":"base","group":"base","priority":0,"when":"amount > 0","points":"amount","balance":"BOTH"}]}
                """);
        var day = Instant.parse("2026-05-30T00:00:00Z");
        var first = registry.createRule("maker", PROGRAM, source, v1, day, null, null);
        registry.transitionStatus("checker", first.getRuleId(), RuleStatus.ACTIVE, "approval-42", 42L, 1);
        assertThat(engine.process(cardSpend("old", 800), MEMBER_REF).totalRedeemableDelta()).isEqualTo(800);
        var v2 = (com.fasterxml.jackson.databind.node.ObjectNode) v1.deepCopy();
        v2.put("previousRuleId", first.getRuleId()).put("limit",1500);
        ((com.fasterxml.jackson.databind.node.ObjectNode) v2.at("/benefits/0")).put("points","amount * 2");
        var cutoff = day.plusSeconds(39600);
        var second = registry.createRule("maker", PROGRAM, source, v2, cutoff, null, null);
        registry.transitionStatus("checker", second.getRuleId(), RuleStatus.ACTIVE, "approval-43", 43L, second.getVersion());
        assertThat(engine.process(cardSpend("late", 100), MEMBER_REF).totalRedeemableDelta()).isEqualTo(100);
        var next = new EarnEvent("new", "v1", cutoff, 1, CUSTOMER, "CARD_SPEND", Map.of("amount", 500, "currency", "USD"));
        assertThat(engine.process(next, MEMBER_REF).totalRedeemableDelta()).isEqualTo(600);
        assertThat(engine.process(next, MEMBER_REF).replayed()).isTrue();
        assertThat(postedGrants()).isEqualTo(3);
    }

    @Test
    void simulateUsesCopiedUsageAndReportsUnknownInputsWithoutWritingGrants() throws Exception {
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","window":"DAY","limit":150,
                 "groups":{"gold":"STACK"},"benefits":[{"key":"bonus","group":"gold","priority":1,
                 "when":"tier == 'GOLD'","points":"amount * 2","balance":"REDEEMABLE"}]}
                """);
        var body = Map.of("policy", mapper.convertValue(spec, Map.class), "samples",List.of(
                Map.of("facts",Map.of("amount",50,"tier","GOLD")),
                Map.of("facts",Map.of("amount",50,"tier","GOLD")),
                Map.of("facts",Map.of("amount",50))));
        for (int n = 0; n < 2; n++) {
            var out = new StringBuilder();
            assertThat(statusOf("/programs/1/policies/simulate", body, out)[0]).as(out.toString()).isEqualTo(200);
            var result = mapper.readTree(out.toString());
            assertThat(result.at("/totalRedeemable").asLong()).isEqualTo(150);
            assertThat(result.at("/samples/1/grants/bonus").asLong()).isEqualTo(50);
            assertThat(result.at("/samples/2/waiting/0").asText()).isEqualTo("gold");
        }
        var delayed = new StringBuilder();
        var policy = ((com.fasterxml.jackson.databind.node.ObjectNode) spec.deepCopy()).put("waitingHours",24);
        var wait = Map.of("policy", mapper.convertValue(policy, Map.class), "samples", List.of(
                Map.of("facts", Map.of("amount",50,"tier","GOLD","membershipHours",23)),
                Map.of("facts", Map.of("amount",50,"tier","GOLD","membershipHours",24))));
        assertThat(statusOf("/programs/1/policies/simulate", wait, delayed)[0]).isEqualTo(200);
        assertThat(mapper.readTree(delayed.toString()).path("totalRedeemable").asLong()).isEqualTo(100);
        seedSourceCap(15L, 20L, null);
        var limited = new StringBuilder();
        assertThat(statusOf("/programs/1/policies/simulate", body, limited)[0]).isEqualTo(200);
        assertThat(mapper.readTree(limited.toString()).path("totalRedeemable").asLong()).isEqualTo(15);
        assertThat(caps.count()).isZero();
        assertThat(postedGrants()).isZero();
        assertThat(idempotency.count()).isZero();
    }

    @Test
    void v1HistoryAndLivePolicyUseTheSameBankCalendarAcrossMidnight() throws Exception {
        var zone = java.time.ZoneId.of(env.getProperty("bank.zone", "UTC"));
        var midnight = java.time.LocalDate.of(2026, 5, 31).atStartOfDay(zone).toInstant();
        for (var at : List.of(midnight.minusSeconds(1), midnight)) {
            var event = new EarnEvent("old-" + at, "v1", at, 1, CUSTOMER, "CARD_SPEND",
                    Map.of("amount", 10, "currency", "USD"));
            replayStore.insertIgnore(event.eventId(), event.source(), CUSTOMER,
                    mapper.writeValueAsString(event.payload()), at);
            engine.process(event, MEMBER_REF);
        }
        var spec = policy("50").put("limit", 50).put("window", "DAY");
        ((com.fasterxml.jackson.databind.node.ObjectNode) spec.at("/benefits/0"))
                .put("when", "(hour == 23 && dayOfWeek == 6) || (hour == 0 && dayOfWeek == 7)");
        var body = Map.of("policy", mapper.convertValue(spec, Map.class),
                "from", midnight.minusSeconds(1).toString(), "to", midnight.plusSeconds(1).toString());
        var report = new StringBuilder();
        assertThat(statusOf("/programs/1/policies/simulate", body, report)[0]).as(report.toString()).isEqualTo(200);
        var output = mapper.readTree(report.toString());
        assertThat(output.get("missing").asInt()).isZero();
        assertThat(output.get("totalRedeemable").asLong()).isEqualTo(100);
        assertThat(caps.count()).isZero();
        assertThat(postedGrants()).isZero();

        release(PROGRAM, spec, midnight.minusSeconds(1));
        assertThat(award("saturday", midnight.minusSeconds(1), 10)).isEqualTo(50);
        assertThat(award("sunday", midnight, 10)).isEqualTo(50);
    }

    @Test
    void dryRunDraftPolicyUsesOnlyItsProgramsPostedHistory() throws Exception {
        var event = cardSpend("preview-source", 100);
        replayStore.insertIgnore(event.eventId(), event.source(), CUSTOMER,
                mapper.writeValueAsString(event.payload()), event.occurredAt());
        engine.process(event, MEMBER_REF);
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"main":"STACK"},"benefits":[
                {"key":"a","group":"main","priority":0,"when":"true","points":"amount","balance":"BOTH"}]}
                """);
        for (int program : List.of(1, 2)) {
            var draft = registry.createRule("maker", program, cardSpendSourceId(), spec, null, null, null);
            var report = new StringBuilder();
            var interval = Map.of("from", "2026-05-30T00:00:00Z", "to", "2026-05-31T00:00:00Z");
            var path = "/programs/" + program + "/rules/" + draft.getRuleId() + "/dry-run";
            assertThat(statusOf(path, interval, report)[0]).as(report.toString()).isEqualTo(200);
            var output = mapper.readTree(report.toString());
            assertThat(output.get("matchedEvents").asInt()).isEqualTo(program == 1 ? 1 : 0);
            assertThat(output.get("totalRedeemable").asLong()).isEqualTo(program == 1 ? 100 : 0);
        }
        assertThat(idempotency.count()).isOne();
    }

    @Test
    void preEnrollmentRequiresAnExistingExceptionAndResolvesOnceWithinItsWindow() throws Exception {
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        var at = Instant.now().minusSeconds(3600);
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","lookbackHours":24,
                 "groups":{"g":"STACK"},"benefits":[
                 {"key":"a","group":"g","priority":0,"when":"true","points":"amount / 50","balance":"BOTH"}]}
                """);
        var draft = registry.createRule("maker", PROGRAM, cardSpendSourceId(), spec, at.minusSeconds(3600), null, null);
        registry.transitionStatus("checker", draft.getRuleId(), RuleStatus.ACTIVE, "a", 1L, 1);
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("[]")));
        CORE.stubFor(get(urlPathEqualTo("/members/enrollment")).willReturn(okJson("""
                {"prior":"FIRST","member":null}""")));
        var event = new EarnEvent("early", "v1", at, 1, CUSTOMER, "CARD_SPEND",
                Map.of("amount", 10000, "currency", "USD"));
        var message = mapper.writeValueAsString(event);
        listener.onEarnEvent(message);
        assertThat(replayStore.resolution("early")).isEqualTo("PLANNED");
        assertThat(postedGrants()).isZero();
        CORE.stubFor(get(urlPathEqualTo("/members/enrollment")).willReturn(okJson("""
                {"prior":"FIRST","member":{"memberId":1000,"programId":1,"status":"ACTIVE","tierCode":"GOLD",
                 "activeSince":"%s"}}""".formatted(at.plusSeconds(1000)))));
        listener.onEarnEvent(message);
        listener.onEarnEvent(message.replace("early", "late"));
        listener.onEarnEvent(message);
        assertThat(replayStore.resolution("early")).isEqualTo("TARGETS");
        assertThat(postedGrants()).isEqualTo(2);
        assertThat(idempotency.findAll()).hasSize(2);
        CORE.stubFor(get(urlPathEqualTo("/members/enrollment")).willReturn(okJson("""
                {"prior":"OPTED_OUT","member":{"memberId":1000,"programId":1,"status":"ACTIVE",
                 "activeSince":"%s"}}""".formatted(at.plusSeconds(1000)))));
        listener.onEarnEvent(message.replace("early", "after-exit"));
        assertThat(replayStore.resolution("after-exit")).isEqualTo("NO_ELIGIBLE_MEMBERS");
        assertThat(postedGrants()).isEqualTo(2);
    }

    @Test
    void enrollmentAndRejoinUseTheirOwnInclusiveWindowsAndApprovedRateDates() throws Exception {
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        var at = Instant.parse("2026-05-30T11:00:00Z");
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("[]")));
        for (long program = 1; program <= 3; program++) {
            boolean returning = program == 3;
            int hours = returning ? 12 : 24;
            var policy = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree("""
                    {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"base":"STACK"},"benefits":[
                     {"key":"a","group":"base","priority":0,"when":"true","points":"amount / 50","balance":"BOTH"}]}
                    """);
            policy.put(returning ? "rejoinHours" : "lookbackHours", hours).put("enrollmentRate", program != 1);
            var first = registry.createRule("maker", program, cardSpendSourceId(), policy, at.minusSeconds(60), null, null);
            registry.transitionStatus("checker", first.getRuleId(), RuleStatus.ACTIVE, "a", program, 1);
            policy.put("previousRuleId", first.getRuleId());
            ((com.fasterxml.jackson.databind.node.ObjectNode) policy.at("/benefits/0")).put("points", "amount / 100");
            var next = registry.createRule("maker", program, cardSpendSourceId(), policy, at.plusSeconds(60), null, null);
            registry.transitionStatus("checker", next.getRuleId(), RuleStatus.ACTIVE, "b", program + 3, 1);
            CORE.stubFor(get(urlPathEqualTo("/members/enrollment")).withQueryParam("programId", equalTo("" + program))
                    .willReturn(okJson("""
                            {"prior":"%s","member":{"memberId":%d,"programId":%d,"status":"ACTIVE","activeSince":"%s"}}
                            """.formatted(returning ? "OPTED_OUT" : "FIRST", 1000 + program, program, at.plusSeconds(3600L * hours)))));
        }
        var payload = Map.<String, Object>of("amount", 10000, "currency", "USD");
        var message = mapper.writeValueAsString(new EarnEvent("boundary", "v1", at, 1, CUSTOMER, "CARD_SPEND", payload));
        listener.onEarnEvent(message);
        listener.onEarnEvent(message);
        listener.onEarnEvent(mapper.writeValueAsString(new EarnEvent("outside", "v1", at.minusNanos(1000),
                1, CUSTOMER, "CARD_SPEND", payload)));
        assertThat(replayStore.resolution("outside")).isEqualTo("NO_ELIGIBLE_MEMBERS");
        assertThat(postedGrants()).isEqualTo(3);
        for (int program = 1; program <= 3; program++) {
            CORE.verify(1, postRequestedFor(urlEqualTo("/ledger/earn-events"))
                    .withRequestBody(matchingJsonPath("$.programId", equalTo("" + program)))
                    .withRequestBody(matchingJsonPath("$.grants[0].redeemableDelta", equalTo(program == 1 ? "200" : "100"))));
        }
    }

    @Test
    void expiredDailyCountersCannotGrantALatePaymentTheLimitAgain() {
        seedSourceCap(100L, null, null);
        activeRule(RATE_RULE);
        assertThat(engine.process(cardSpend("old-80", 800000), MEMBER_REF).totalRedeemableDelta()).isEqualTo(80);
        capPurgeJob.purge();
        assertThat(engine.process(cardSpend("late-80", 800000), MEMBER_REF).totalRedeemableDelta()).isEqualTo(20);
        capPurgeJob.purge();
        assertThat(engine.process(cardSpend("last", 10000), MEMBER_REF).totalRedeemableDelta()).isZero();
    }

    @Test
    void policyScopeCannotBroadenParentPermissionsOrReadUnregisteredFields() throws Exception {
        var spec = mapper.createObjectNode();
        spec.put("dslVersion", 2).put("earnSource", "CARD_SPEND");
        spec.putObject("groups").put("g","STACK");
        spec.putArray("benefits").addObject().put("key","a").put("group","g").put("priority",1)
                .put("when","true").put("points","amount").put("balance","BOTH");
        for (var invalid : List.of(spec.deepCopy().put("lookbackHours", 25), spec.deepCopy().put("maxTokens", 200),
                spec.deepCopy().put("rejoinHours", 1), spec.deepCopy().put("limit", 9001))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> registry.createRule("maker", invalid.has("limit") ? 3L : PROGRAM,
                    cardSpendSourceId(), invalid, null, null, null)).hasMessageContaining("limit");
        }
        spec.putArray("facts").addObject().put("name","score").put("type","NUMBER").put("version",1)
                .put("source","scores").put("field","privateData").put("maxAgeSeconds",900);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> registry.createRule("maker", PROGRAM,
                cardSpendSourceId(), spec, null, null, null)).hasMessageContaining("field");
        assertThat(ruleRepo.count()).isZero();
    }

    @Test
    void anEventCannotForgeExternalFactsAndOnlyTheMissingProgramResumes() throws Exception {
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"g":"STACK"},
                 "facts":[{"name":"score","type":"NUMBER","version":1,"source":"scores",
                           "field":"rating","maxAgeSeconds":900}],
                 "benefits":[{"key":"a","group":"g","priority":0,"when":"score >= 70","points":"100","balance":"BOTH"}]}
                """);
        var at = Instant.now().minusSeconds(3600);
        var draft = registry.createRule("maker", PROGRAM, cardSpendSourceId(), spec, at.minusSeconds(1), null, null);
        registry.transitionStatus("checker", draft.getRuleId(), RuleStatus.ACTIVE, "a", 1L, 1);
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("""
                [{"memberId":41,"programId":1,"status":"ACTIVE"},{"memberId":42,"programId":2,"status":"ACTIVE"}]
                """)));
        var event = new EarnEvent("fraud-proof", "v1", at, 1, CUSTOMER, "CARD_SPEND",
                Map.of("amount", 10000, "currency", "USD", "score", 99));
        var message = mapper.writeValueAsString(event);
        String path = "/programs/1/policies/facts/scores";
        var current = Map.of("customerId", CUSTOMER, "observedAt", at.minusSeconds(20).toString(),
                "fields", Map.of("rating", 80));
        assertThat(statusOf(path, current, new StringBuilder())[0]).isEqualTo(403);
        for (long internal : List.of(-3L, 0L)) {
            http.post().uri(path).header("X-Service-Key","test-fixture-key")
                    .body(Map.of("customerId", internal, "observedAt", at.toString(), "fields", Map.of("rating", 85)))
                    .retrieve().toBodilessEntity();
        }
        for (long delta : List.of(-901L, 60L)) {
            http.post().uri(path).header("X-Service-Key","test-fixture-key")
                    .body(Map.of("customerId", CUSTOMER, "observedAt", at.plusSeconds(delta).toString(),
                            "fields", Map.of("rating", 90))).retrieve().toBodilessEntity();
        }
        listener.onEarnEvent(message);
        assertThat(postedGrants()).isZero();
        assertThat(replayStore.resolution(event.eventId())).isEqualTo("PLANNED");
        assertThat(idempotency.count()).isOne();
        http.post().uri(path).header("X-Service-Key","test-fixture-key").body(current).retrieve().toBodilessEntity();
        var interval = Map.of("policy", mapper.convertValue(spec,Map.class), "from", at.minusSeconds(1).toString(),
                "to", at.plusSeconds(1).toString());
        var forecast = mapper.readTree(http.post().uri("/programs/1/policies/simulate").body(interval)
                .retrieve().body(String.class));
        assertThat(forecast.get("totalRedeemable").asLong()).isEqualTo(100);
        assertThat(forecast.get("missing").asInt()).isOne(); // The original decision still awaits retry.
        assertThat(postedGrants()).isZero();
        listener.onEarnEvent(message);
        listener.onEarnEvent(message);
        assertThat(postedGrants()).isOne();
        assertThat(idempotency.count()).isEqualTo(2);
        assertThat(replayStore.resolution(event.eventId())).isEqualTo("TARGETS");
        var changed = mapper.readTree(spec.toString().replace("rating","alternative"));
        var request = Map.of("policy", mapper.convertValue(changed,Map.class), "from", at.minusSeconds(1).toString(),
                "to", at.plusSeconds(1).toString());
        var view = new StringBuilder();
        assertThat(statusOf("/programs/1/policies/simulate",request,view)[0]).isEqualTo(200);
        assertThat(mapper.readTree(view.toString()).path("missing").asInt()).isOne();
        assertThat(mapper.readTree(view.toString()).path("totalRedeemable").asLong()).isZero();
    }

    @Test
    void historyRechecksRequiredReferencesWithoutChangingThePostedDecision() throws Exception {
        var spec = policy("score");
        spec.putArray("facts").addObject().put("name","score").put("type","NUMBER").put("version",1)
                .put("source","verified").put("field","rating").put("maxAgeSeconds",60);
        release(PROGRAM, spec, Instant.EPOCH);
        var event = cardSpend("saved-rating", 100);
        var at = event.occurredAt();
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        String insert = """
                insert into policy_fact(program_id,customer_id,source,observed_at,fields,source_ref)
                values (1,?,'verified',?,?::jsonb,?)
                """;
        db.update(insert, CUSTOMER, java.sql.Timestamp.from(at.minusSeconds(10)), "{\"rating\":5}", "FIRST");
        replayStore.insertIgnore(event.eventId(), event.source(), CUSTOMER, mapper.writeValueAsString(event.payload()), at);
        engine.processTargets(event, List.of(MEMBER_REF), true);
        var request = Map.of("policy", mapper.convertValue(spec, Map.class),
                "from", at.minusSeconds(1).toString(), "to", at.plusSeconds(1).toString());
        String simulate = "/programs/1/policies/simulate";
        String decision = "/programs/1/policies/decisions?eventId=saved-rating";
        db.update(insert, CUSTOMER, java.sql.Timestamp.from(at), "{\"rating\":9}", "SECOND");
        var frozen = mapper.readTree(http.post().uri(simulate).body(request).retrieve().body(String.class));
        assertThat(frozen.get("totalRedeemable").asLong()).isEqualTo(5);

        // Model evidence retained before references became mandatory.
        db.update("update policy_decision set facts=facts #- '{_source.score,reference}' where event_id='saved-rating'");
        db.update("update policy_fact set source_ref=null where source='verified'");
        var before = mapper.readTree(http.get().uri(decision).retrieve().body(String.class));
        var missing = mapper.readTree(http.post().uri(simulate).body(request).retrieve().body(String.class));
        assertThat(missing.get("totalRedeemable").asLong()).isZero();
        assertThat(missing.get("previousRedeemable").asLong()).isEqualTo(5);
        assertThat(missing.get("missing").asInt()).isOne();

        // A later observation from a text mapping cannot supply the numeric rating.
        db.update(insert, CUSTOMER, java.sql.Timestamp.from(at.minusSeconds(5)), "{\"rating\":\"9\"}", "TEXT");
        db.update(insert, CUSTOMER, java.sql.Timestamp.from(at.minusSeconds(60)), "{\"rating\":7}", "VALID");
        var replaced = mapper.readTree(http.post().uri(simulate).body(request).retrieve().body(String.class));
        assertThat(replaced.get("totalRedeemable").asLong()).isEqualTo(7);
        assertThat(replaced.get("missing").asInt()).isZero();
        assertThat(mapper.readTree(http.get().uri(decision).retrieve().body(String.class))).isEqualTo(before);
        assertThat(postedGrants()).isOne();
        CORE.verify(0, getRequestedFor(urlPathEqualTo("/verified")));
    }

    @Test
    void duplicateCapReleaseRestoresOnlyTheDebitedPartToTheOriginalWindow() throws Exception {
        seedSourceCap(100L, null, null);
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","limit":100,"restoreCap":true,
                 "groups":{"g":"STACK"},"benefits":[{"key":"base","group":"g","priority":0,
                 "when":"true","points":"amount","balance":"BOTH","proportional":true}]}
                """);
        var draft = registry.createRule("maker", PROGRAM, cardSpendSourceId(), spec, Instant.EPOCH, null, null);
        registry.transitionStatus("checker", draft.getRuleId(), RuleStatus.ACTIVE, "a", 1L, 1);
        assertThat(engine.process(cardSpend("payment", 100), MEMBER_REF).totalRedeemableDelta()).isEqualTo(100);
        var request = CORE.findAll(postRequestedFor(urlEqualTo("/ledger/earn-events"))).getFirst();
        var ref = mapper.readTree(request.getBodyAsString()).at("/grants/0/sourceRef").asText();
        var release = mapper.writeValueAsString(Map.of("eventId","cap-22","eventType","CapReleased",
                "originalEventId","payment","sourceRef",ref,"memberId",MEMBER,"programId",PROGRAM,
                "schemaVersion",1,"points",40));
        capPurgeJob.purge();
        capReleases.receive(release);
        capReleases.receive(release);
        assertThat(engine.process(cardSpend("after", 100), MEMBER_REF).totalRedeemableDelta()).isEqualTo(40);
        assertThat(engine.process(cardSpend("again", 100), MEMBER_REF).totalRedeemableDelta()).isZero();
        capReleases.receive(release.replace("cap-22", "cap-23").replace("\"points\":40", "\"points\":60"));
        assertThat(engine.process(cardSpend("final", 100), MEMBER_REF).totalRedeemableDelta()).isEqualTo(60);
    }
    @Autowired io.github.batnam.loyalty.earning.policy.CapReleases capReleases;

    @org.springframework.test.context.bean.override.mockito.MockitoBean(name = "policyClock")
    java.time.Clock policyClock;

    @Test
    void closingInEventOrderDefersLaterPurchasesAndReportsDifferencesForLateReview() throws Exception {
        var at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.DAYS);
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","limit":100,"closeAfterHours":2,"lateHours":24,
                 "groups":{"g":"STACK"},"benefits":[{"key":"base","group":"g","priority":0,
                 "when":"true","points":"amount","balance":"BOTH","proportional":true}]}
                """);
        var draft = registry.createRule("maker", PROGRAM, cardSpendSourceId(), spec, at, null, null);
        registry.transitionStatus("checker", draft.getRuleId(), RuleStatus.ACTIVE, "a", 1L, 1);
        var earlier = new EarnEvent("A", "v1", at.plusSeconds(10), 1, CUSTOMER, "CARD_SPEND",
                Map.of("amount", 80, "currency","USD"));
        var later = new EarnEvent("B", "v1", at.plusSeconds(20), 1, CUSTOMER, "CARD_SPEND", earlier.payload());
        var late = new EarnEvent("L", "v1", at.plusSeconds(5), 1, CUSTOMER, "CARD_SPEND", earlier.payload());
        var end = at.plusSeconds(26*3600);
        org.mockito.Mockito.when(policyClock.instant()).thenReturn(end.minusSeconds(1));
        for (var event : List.of(later, earlier, late)) {
            replayStore.insertIgnore(event.eventId(), event.source(), CUSTOMER,
                    mapper.writeValueAsString(event.payload()), event.occurredAt());
        }
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        db.update("update earn_event_log set received_at=? where event_id='L'", java.sql.Timestamp.from(end.plusSeconds(1)));
        engine.processTargets(later, List.of(MEMBER_REF), true);
        assertThat(postedGrants()).isZero();
        org.mockito.Mockito.when(policyClock.instant()).thenReturn(end);
        assertThat(engine.processTargets(later, List.of(), true)).isEmpty();
        assertThat(engine.processTargets(earlier, List.of(MEMBER_REF), true).getFirst().totalRedeemableDelta()).isEqualTo(80);
        assertThat(engine.processTargets(later, List.of(), true).getFirst().totalRedeemableDelta()).isEqualTo(20);
        org.mockito.Mockito.when(policyClock.instant()).thenReturn(end.plusSeconds(1));
        assertThat(engine.processTargets(late, List.of(MEMBER_REF), true).getFirst().totalRedeemableDelta()).isZero();
        assertThat(db.queryForObject("select state from policy_decision where event_id='L'", String.class))
                .isEqualTo("REVIEW_LATE");
        var out = new StringBuilder();
        var request = Map.of("policy", mapper.convertValue(spec, Map.class), "from", at.toString(), "to", end.toString());
        assertThat(statusOf("/programs/1/policies/simulate", request, out)[0]).isEqualTo(200);
        var changes = mapper.readTree(out.toString()).path("changes");
        assertThat(changes.at("/0/redeemable").asLong()).isEqualTo(80);
        assertThat(changes.at("/1/redeemable").asLong()).isEqualTo(-60);
        assertThat(postedGrants()).isEqualTo(2);
    }

    @Test
    void shadowReleaseLeavesLegacyAwardUntouchedAndExposesScopedEvidence() throws Exception {
        activeRule(RATE_RULE);
        var draft = registry.createRule("maker", PROGRAM, cardSpendSourceId(), mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","limit":100,"shadow":true,
                 "groups":{"g":"STACK"},"benefits":[{"key":"candidate","group":"g","priority":0,
                 "when":"true","points":"80","balance":"BOTH"}]}
                """), Instant.EPOCH, null, null);
        registry.transitionStatus("checker", draft.getRuleId(), RuleStatus.ACTIVE, "b", 2L, 1);
        for (int i = 0; i < 2; i++) {
            var event = cardSpend("watch" + i, 30000);
            assertThat(engine.process(event, MEMBER_REF).totalRedeemableDelta()).isEqualTo(3);
            assertThat(engine.process(event, MEMBER_REF).replayed()).isTrue();
            var trace = mapper.readTree(http.get().uri("/programs/1/policies/decisions?eventId=watch" + i)
                    .retrieve().body(String.class));
            assertThat(trace.path("state").asText()).isEqualTo("SHADOW");
            assertThat(trace.at("/result/grants/candidate").asLong()).isEqualTo(i == 0 ? 80 : 20);
            assertThat(trace.path("redeemable").asLong()).isEqualTo(3);
            assertThat(trace.has("facts")).isFalse();
            assertThat(trace.has("customerId")).isFalse();
        }
        int status = http.get().uri("/programs/2/policies/decisions?eventId=watch0")
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(status).isEqualTo(404);
        assertThat(postedGrants()).isEqualTo(2);
    }

    @Test
    void unknownHistoryInOneProgramDoesNotHoldOrReopenAnother() throws Exception {
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        activeRule(RATE_RULE);
        var event = mapper.writeValueAsString(cardSpend("gap-on-two", 25000));
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("""
                [{"memberId":41,"programId":1,"status":"ACTIVE"},
                 {"memberId":42,"programId":2,"status":"HISTORY_UNKNOWN"}]
                """)));
        listener.onEarnEvent(event);
        assertThat(postedGrants()).isOne();
        assertThat(replayStore.resolution("gap-on-two")).isEqualTo("PLANNED");
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("""
                [{"memberId":42,"programId":2,"status":"ACTIVE"}]
                """)));
        listener.onEarnEvent(event);
        listener.onEarnEvent(event);
        assertThat(postedGrants()).isOne();
        assertThat(idempotency.count()).isEqualTo(2);
        assertThat(replayStore.resolution("gap-on-two")).isEqualTo("TARGETS");
    }

    @Test
    void retryUsesSavedProgressBeforeReopeningRepairedMemberships() throws Exception {
        activeRule(RATE_RULE);
        var event = cardSpend("repaired", 25000);
        replayStore.insertIgnore(event.eventId(), event.source(), CUSTOMER,
                mapper.writeValueAsString(event.payload()), event.occurredAt());
        var targets = List.of(new MemberRef(41L,1L,"HISTORY_UNKNOWN",null),
                new MemberRef(42L,2L,"HISTORY_UNKNOWN",null));
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("""
                [{"memberId":41,"programId":1,"status":"ACTIVE"},{"memberId":42,"programId":2,"status":"ACTIVE"}]
                """)));
        CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).withRequestBody(matchingJsonPath("$.programId",equalTo("2")))
                .willReturn(aResponse().withStatus(503)));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.processTargets(event, targets, true))
                .isInstanceOf(org.springframework.web.client.RestClientException.class);
        var progress = idempotency.findByEventIdOrderByProgramId(event.eventId());
        assertThat(progress.getFirst().getPendingRequest()).isNull();
        String pending = progress.getLast().getPendingRequest();
        assertThat(mapper.readTree(pending).get("grants")).isEmpty();
        assertThat(replayStore.resolution(event.eventId())).isEqualTo("PLANNED");

        CORE.resetRequests();
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(aResponse().withStatus(503)));
        CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).willReturn(okJson("[]")));
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        listener.onEarnEvent(mapper.writeValueAsString(event));
        CORE.verify(0, getRequestedFor(urlPathEqualTo("/members/earn-targets")));
        CORE.verify(0, postRequestedFor(urlEqualTo("/ledger/earn-events/no-targets")));
        var attempts = CORE.findAll(postRequestedFor(urlEqualTo("/ledger/earn-events")));
        assertThat(attempts).hasSize(1);
        assertThat(mapper.readTree(attempts.getFirst().getBodyAsString())).isEqualTo(mapper.readTree(pending));
        assertThat(replayStore.resolution(event.eventId())).isEqualTo("TARGETS");
        assertThat(outbox.count()).isOne();
    }

    private EarnEvent independentGroups() throws Exception {
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"a":"STACK","b":"STACK"},
                 "facts":[{"name":"score","type":"NUMBER","version":1,"source":"scores",
                           "field":"rating","maxAgeSeconds":900}],
                 "benefits":[{"key":"base","group":"a","priority":0,"when":"true","points":"50","balance":"BOTH"},
                             {"key":"extra","group":"b","priority":1,"when":"score > 1","points":"30","balance":"BOTH"}]}
                """);
        var at = Instant.now().minusSeconds(3600);
        var draft = registry.createRule("maker", PROGRAM, cardSpendSourceId(), spec, at.minusSeconds(1), null, null);
        registry.transitionStatus("checker", draft.getRuleId(), RuleStatus.ACTIVE, "a", 1L, 1);
        var event = new EarnEvent("groups", "v1", at, 1, CUSTOMER, "CARD_SPEND", Map.of("amount",100,"currency","USD"));
        replayStore.insertIgnore("groups", "CARD_SPEND", CUSTOMER, mapper.writeValueAsString(event.payload()), at);
        return event;
    }

    private void provideScore(EarnEvent event) {
        http.post().uri("/programs/1/policies/facts/scores").header("X-Service-Key","test-fixture-key")
                .body(Map.of("customerId",CUSTOMER,"observedAt",event.occurredAt().minusSeconds(10).toString(),
                        "fields",Map.of("rating",80))).retrieve().toBodilessEntity();
    }

    @Test
    void independentBenefitCanPostBeforeAnotherGroupGetsItsObservation() throws Exception {
        var event = independentGroups();
        engine.processTargets(event, List.of(MEMBER_REF), true);
        assertThat(replayStore.resolution("groups")).isEqualTo("PLANNED");
        var queue = mapper.readTree(http.get().uri("/programs/1/policies/pending").retrieve().body(String.class));
        assertThat(queue.path("pending").asLong()).isEqualTo(1);
        assertThat(queue.path("warning").asBoolean()).isTrue();
        assertThat(mapper.readTree(http.get().uri("/programs/2/policies/pending").retrieve().body(String.class))
                .path("warning").asBoolean()).isFalse();
        var trace = mapper.readTree(http.get().uri("/programs/1/policies/decisions?eventId=groups").retrieve().body(String.class));
        assertThat(trace.path("redeemable").asLong()).isEqualTo(50);
        assertThat(trace.path("deliveryPending").asBoolean()).isFalse();
        assertThat(engine.processTargets(event, List.of(), true)).isEmpty();
        assertThat(postedGrants()).isOne();
        provideScore(event);
        assertThat(engine.processTargets(event, List.of(), true).getFirst().totalRedeemableDelta()).isEqualTo(80);
        assertThat(engine.processTargets(event, List.of(), true)).isEmpty();
        assertThat(replayStore.resolution("groups")).isEqualTo("TARGETS");
        assertThat(idempotency.count()).isOne();
    }

    private void assertGroupProgress(EarnEvent event, long points, boolean pending, int incomplete) throws Exception {
        String path = "/programs/1/policies/";
        var decision = mapper.readTree(http.get().uri(path+"decisions?eventId=groups").retrieve().body(String.class));
        assertThat(decision.get("deliveryPending").asBoolean()).isEqualTo(pending);
        assertThat(decision.get("redeemable").asLong()).isEqualTo(points);
        assertThat(decision.get("qualifying").asLong()).isEqualTo(points);
        var at = event.occurredAt();
        var request = Map.of("policy", mapper.convertValue(policy("80"), Map.class),
                "from", at.minusSeconds(1).toString(), "to", at.plusSeconds(1).toString());
        var history = mapper.readTree(http.post().uri(path+"simulate").body(request).retrieve().body(String.class));
        assertThat(history.get("previousRedeemable").asLong()).isEqualTo(points);
        assertThat(history.get("previousQualifying").asLong()).isEqualTo(points);
        assertThat(history.get("missing").asInt()).isEqualTo(incomplete);
        var queue = mapper.readTree(http.get().uri(path+"pending").retrieve().body(String.class));
        assertThat(queue.get("pending").asInt()).isEqualTo(incomplete);
    }

    @Test
    void pendingSupplementIsCountedOnceUntilCoreConfirms() throws Exception {
        var event = independentGroups();
        engine.processTargets(event, List.of(MEMBER_REF), true);
        assertGroupProgress(event, 50, false, 1);
        provideScore(event);
        var lost = CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).willReturn(aResponse().withStatus(503)));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.processTargets(event, List.of(), true))
                .isInstanceOf(org.springframework.web.client.RestClientException.class);
        assertGroupProgress(event, 80, true, 1);
        assertThat(outbox.count()).isZero();
        CORE.removeStub(lost);
        engine.processTargets(event, List.of(), true);
        assertGroupProgress(event, 80, false, 0);
        assertThat(outbox.count()).isOne();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void latePartialConfirmationCannotReopenTheFinalDecision(boolean finalPending) throws Exception {
        var event = independentGroups();
        var received = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive()).isFalse();
            var response = call.callRealMethod();
            received.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return response;
        }).when(ledger).postEvent(org.mockito.ArgumentMatchers.argThat(r -> Boolean.TRUE.equals(r.partial())));
        var partial = CompletableFuture.supplyAsync(() -> engine.processTargets(event, List.of(MEMBER_REF), true));
        try {
            assertThat(received.await(10, TimeUnit.SECONDS)).isTrue();
            assertGroupProgress(event, 0, true, 1);
            assertThat(outbox.count()).isZero();
            provideScore(event);
            if (finalPending) {
                var lost = CORE.stubFor(post(urlEqualTo("/ledger/earn-events")).willReturn(aResponse().withStatus(503)));
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.processTargets(event, List.of(), true))
                        .isInstanceOf(org.springframework.web.client.RestClientException.class);
                CORE.removeStub(lost);
            } else {
                assertThat(engine.processTargets(event, List.of(), true).getFirst().totalRedeemableDelta()).isEqualTo(80);
            }
        } finally {
            release.countDown();
        }
        assertThat(partial.get(10, TimeUnit.SECONDS).getFirst().replayed()).isTrue();
        if (finalPending) {
            assertGroupProgress(event, 80, true, 1);
            assertThat(outbox.count()).isZero();
            new org.springframework.jdbc.core.JdbcTemplate(dataSource).update(
                    "update idempotency_key set next_attempt=now() where event_id=?", event.eventId());
            delivery.retryPending();
        }
        assertGroupProgress(event, 80, false, 0);
        assertThat(engine.processTargets(event, List.of(), true)).isEmpty();
        assertThat(outbox.count()).isOne();
        var earned = pointsEarnedOutbox();
        assertThat(earned.get("totalRedeemableDelta").asLong()).isEqualTo(80);
        assertThat(earned.get("entryIds").toString()).isEqualTo("[777,778]");
    }

    @Test
    void lostPreArchiveUsageBlocksAnExpiredWindowUntilRepair() throws Exception {
        seedSourceCap(100L, null, null);
        activeRule(RATE_RULE);
        var event = cardSpend("before-archive", 800000);
        replayStore.insertIgnore(event.eventId(), event.source(), CUSTOMER,
                mapper.writeValueAsString(event.payload()), event.occurredAt());
        assertThat(engine.process(event, MEMBER_REF).totalRedeemableDelta()).isEqualTo(80);
        capPurgeJob.purge();
        new org.springframework.jdbc.core.JdbcTemplate(dataSource).update("delete from cap_history");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.process(cardSpend("late", 800000), MEMBER_REF))
                .hasMessageContaining("CAP_HISTORY_UNKNOWN");
        assertThat(postedGrants()).isEqualTo(1);
        assertThat(idempotency.findAll()).hasSize(1);
    }

    @Test
    void upgradingTenOfFiftyDependenciesRejectsTheWholeStaleSet() throws Exception {
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"g":"STACK"},
                 "facts":[{"name":"rate","type":"NUMBER","version":1,"expression":"amount / 10"}],
                 "benefits":[{"key":"a","group":"g","priority":1,"balance":"BOTH","when":"true","points":"rate"}]}
                """);
        long source = cardSpendSourceId();
        var ids = new java.util.ArrayList<Long>();
        for (int i=0; i<50; i++)
            ids.add(registry.createRule("maker",PROGRAM,source,spec,null,null,null).getRuleId());
        String path = "/programs/1/policies";
        var deps = path + "/dependencies?fact=rate&version=";
        assertThat(http.get().uri(deps+"1").retrieve().body(List.class)).hasSize(50);
        var replacement = Map.of("name","rate","version",2,"type","NUMBER","expression","amount / 5");
        var selected = ids.stream().limit(10).map(id -> Map.of("ruleId",id,"version",1)).toList();
        var body = Map.of("previousVersion",1,"replacement",replacement,"rules",selected);
        var first = http.post().uri(path+"/upgrades").header("X-Actor-Id","maker")
                .body(body).retrieve().body(Map.class);
        var second = http.post().uri(path+"/upgrades").header("X-Actor-Id","maker")
                .body(Map.of("previousVersion",1,"replacement",replacement,"rules",List.of(selected.getLast())))
                .retrieve().body(Map.class);
        var approval = Map.of("status","ACTIVE","approvalRequestId",37,"bepApprovalRef","a","expectedVersion",1);
        http.patch().uri("/fact-upgrades/"+second.get("upgradeId")).header("X-Actor-Id","checker")
                .body(approval).retrieve().toBodilessEntity();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                http.patch().uri("/fact-upgrades/"+first.get("upgradeId")).header("X-Actor-Id","checker")
                        .body(approval).retrieve().toBodilessEntity())
                .isInstanceOf(org.springframework.web.client.HttpClientErrorException.Conflict.class);
        assertThat(http.get().uri(deps+"1").retrieve().body(List.class)).hasSize(49);
        var revised = http.post().uri(path+"/upgrades").header("X-Actor-Id","maker")
                .body(Map.of("previousVersion",1,"replacement",replacement,"rules",selected.subList(0,9)))
                .retrieve().body(Map.class);
        for (int i=0; i<2; i++)
            http.patch().uri("/fact-upgrades/"+revised.get("upgradeId")).header("X-Actor-Id","checker")
                    .body(Map.of("status","ACTIVE","approvalRequestId",38,"bepApprovalRef","b","expectedVersion",1))
                    .retrieve().toBodilessEntity();
        assertThat(http.get().uri(deps+"1").retrieve().body(List.class)).hasSize(40);
        assertThat(http.get().uri(deps+"2").retrieve().body(List.class)).hasSize(10);
    }

    @Test
    void singleApprovalCannotExceedTheConfiguredRedeemableValue() throws Exception {
        var event = new EarnEvent("impact", "loyalty.earn.translated.v1", Instant.now().minusSeconds(90),
                1, CUSTOMER, "CARD_SPEND", Map.of("amount",100,"currency","VND"));
        replayStore.insertIgnore(event.eventId(), event.source(), CUSTOMER, mapper.writeValueAsString(event.payload()), event.occurredAt());
        engine.process(event, new MemberRef(MEMBER,4L,"ACTIVE",java.math.BigDecimal.ONE));
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"g":"STACK"},"benefits":[
                 {"key":"a","group":"g","priority":1,"when":"true","points":"amount","balance":"BOTH"}]}
                """);
        var draft = registry.createRule("maker",4L,cardSpendSourceId(),spec,null,null,null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                registry.transitionStatus("checker",draft.getRuleId(),RuleStatus.ACTIVE,"proof",41L,1))
                .hasMessageContaining("insufficient impact");
        assertThat(registry.getRule(draft.getRuleId()).getStatus()).isEqualTo(RuleStatus.DRAFT);
        var report = new StringBuilder();
        var sample = Map.of("policy",mapper.convertValue(spec,Map.class),"samples",List.of(Map.of("facts",Map.of("amount",100))));
        assertThat(statusOf("/programs/4/policies/simulate",sample,report)[0]).isEqualTo(200);
        assertThat(mapper.readTree(report.toString()).path("affectedAmount").asLong()).isEqualTo(500);
        assertThat(mapper.readTree(report.toString()).path("currency").asText()).isEqualTo("VND");
    }

    @Test
    void noGrantIsNotEvidenceOfLostCapUsage() throws Exception {
        seedSourceCap(100L,null,null);
        activeRule(RATE_RULE);
        var first = cardSpend("ignored",1);
        replayStore.insertIgnore(first.eventId(),first.source(),CUSTOMER,mapper.writeValueAsString(first.payload()),first.occurredAt());
        assertThat(engine.process(first,MEMBER_REF).totalRedeemableDelta()).isZero();
        assertThat(engine.process(cardSpend("real",800000),MEMBER_REF).totalRedeemableDelta()).isEqualTo(80);
    }

    @Test
    void restoredQuotaCannotReplaceAPreviouslySettledGroup() throws Exception {
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"a":"PRIORITY","b":"STACK"},"restoreCap":true,
                 "facts":[{"name":"score","type":"NUMBER","version":1,"source":"scores",
                           "field":"rating","maxAgeSeconds":900}],
                 "benefits":[{"key":"first","group":"a","priority":0,"when":"true","points":"100","cap":100,"balance":"BOTH"},
                             {"key":"fallback","group":"a","priority":1,"when":"true","points":"50","balance":"BOTH"},
                             {"key":"extra","group":"b","priority":2,"when":"amount > 9 && score > 0","points":"30","balance":"BOTH"}]}
                """);
        var draft = registry.createRule("maker", PROGRAM, cardSpendSourceId(), spec, Instant.EPOCH,null,null);
        registry.transitionStatus("checker",draft.getRuleId(),RuleStatus.ACTIVE,"a",1L,1);
        assertThat(engine.process(cardSpend("prior",1),MEMBER_REF).totalRedeemableDelta()).isEqualTo(100);
        var event = cardSpend("later",100);
        replayStore.insertIgnore("later",event.source(),CUSTOMER,mapper.writeValueAsString(event.payload()),event.occurredAt());
        assertThat(engine.processTargets(event,List.of(MEMBER_REF),true).getFirst().totalRedeemableDelta()).isEqualTo(50);
        capReleases.receive(mapper.writeValueAsString(Map.of("eventId","cap-777","eventType","CapReleased",
                "originalEventId","prior","sourceRef","prior:"+draft.getRuleId()+".0","memberId",MEMBER,"programId",PROGRAM,
                "schemaVersion",1,"points",100)));
        http.post().uri("/programs/1/policies/facts/scores").header("X-Service-Key","test-fixture-key")
                .body(Map.of("customerId",CUSTOMER,"observedAt",event.occurredAt().minusSeconds(1).toString(),
                             "fields",Map.of("rating", 80))).retrieve().toBodilessEntity();
        assertThat(engine.processTargets(event,List.of(),true).getFirst().totalRedeemableDelta()).isEqualTo(80);
    }

    @Test
    void stricterCampaignBoundsBlockOldDraftsAndApplyAtMandatoryBoundary() throws Exception {
        var spec = mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","limit":5000,"groups":{"g":"STACK"},"benefits":[
                {"key":"base","group":"g","priority":0,"when":"true","points":"amount","balance":"BOTH"}]}
                """);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        var cutoff = Instant.parse("2026-05-30T10:00:00Z");
        long source = cardSpendSourceId();
        var published = registry.createRule("maker",PROGRAM,source,spec,Instant.EPOCH,null,80L);
        registry.transitionStatus("checker",published.getRuleId(),RuleStatus.ACTIVE,"proof",91L,1);
        var draft = registry.createRule("maker",PROGRAM,source,spec,cutoff,null,80L);
        // Both rows predate the deployment lowering its limit to 5000.
        db.update("update earning_rule set dsl_json=jsonb_set(dsl_json,'{limit}','10000') where campaign_id=80");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                registry.transitionStatus("checker",draft.getRuleId(),RuleStatus.ACTIVE,"proof",92L,1))
                .hasMessageContaining("current deployment");
        var affected = http.get().uri("/programs/1/policies/limit-changes").retrieve().body(List.class);
        assertThat(affected).hasSize(2);
        var early = new EarnEvent("before", "v1",cutoff.minusSeconds(1),1,CUSTOMER,"CARD_SPEND",
                Map.of("amount",6000,"currency","USD"));
        assertThat(engine.process(early,MEMBER_REF).totalRedeemableDelta()).isEqualTo(6000);
        assertThat(engine.process(cardSpend("at-limit",6000),MEMBER_REF).totalRedeemableDelta()).isZero();
        assertThat(engine.process(cardSpend("fresh",6000),new MemberRef(41L,1L,"ACTIVE",java.math.BigDecimal.ONE))
                .totalRedeemableDelta()).isEqualTo(5000);
    }

    private com.fasterxml.jackson.databind.node.ObjectNode policy(String points) throws Exception {
        var spec = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree("""
                {"dslVersion":2,"earnSource":"CARD_SPEND","groups":{"base":"STACK"},
                 "benefits":[{"key":"a","group":"base","priority":0,"when":"true","balance":"BOTH"}]}
                """);
        ((com.fasterxml.jackson.databind.node.ObjectNode) spec.at("/benefits/0")).put("points", points);
        return spec;
    }

    private EarningRule release(long program, JsonNode spec, Instant start) {
        var draft = registry.createRule("maker", program, cardSpendSourceId(), spec, start, null, null);
        return registry.transitionStatus("checker", draft.getRuleId(), RuleStatus.ACTIVE, "approved", draft.getRuleId(), 1);
    }

    @Test
    void unknownSyntaxStopsOnlyTheAffectedProgramAtFirstDelivery() throws Exception {
        var at = Instant.parse("2026-05-30T10:00:00Z");
        release(1, policy("100"), at);
        var second = release(2, policy("150"), at);
        release(3, policy("200"), at);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        db.update("update earning_rule set dsl_json=dsl_json || '{\"futureNode\":true}'::jsonb where rule_id=?",
                second.getRuleId());
        var event = cardSpend("unknown-dsl", 10000);
        replayStore.save(io.github.batnam.loyalty.earning.replay.EarnEventLog.of(
                event.eventId(),event.source(),CUSTOMER,"{}",at));
        var targets = List.of(MEMBER_REF,new MemberRef(42L,2L,"ACTIVE",null),new MemberRef(43L,3L,"ACTIVE",null));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.processTargets(event,targets,true))
                .hasMessageContaining("futureNode");
        assertThat(postedGrants()).isEqualTo(2);
        assertThat(replayStore.resolution(event.eventId())).isEqualTo("PLANNED");
        assertThat(idempotency.count()).isEqualTo(2);
    }

    @Test
    void staleShadowDoesNotBlockTheLiveAward() throws Exception {
        activeRule(RATE_RULE);
        var release = release(1,policy("100").put("shadow",true), Instant.EPOCH);
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        var message = mapper.writeValueAsString(cardSpend("stale-shadow", 30000));
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson(
                """
                [{"memberId":41,"programId":1,"status":"HISTORY_UNKNOWN"}]""")));
        listener.onEarnEvent(message);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        db.update("update earning_rule set version=2 where rule_id=?",release.getRuleId());
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson(
                """
                [{"memberId":41,"programId":1,"status":"ACTIVE"}]""")));
        listener.onEarnEvent(message);
        listener.onEarnEvent(message);
        assertThat(postedGrants()).isOne();
        assertThat(db.queryForObject("select state from policy_decision where event_id='stale-shadow'",String.class))
                .isEqualTo("SHADOW_ERROR");
    }

    @Test
    void shadowRespectsRemainingSourceCapacityWithoutConsumingIt() throws Exception {
        seedSourceCap(15L,null,null);
        activeRule(RATE_RULE);
        release(1,policy("100").put("shadow",true), Instant.EPOCH);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        for (int i = 0; i < 2; i++) {
            var event = cardSpend("shadow-source" + i, 30000);
            assertThat(engine.process(event,MEMBER_REF).totalRedeemableDelta()).isEqualTo(3);
            assertThat(db.queryForObject("select result->'grants'->>'a' from policy_decision where event_id=?",
                    Long.class, event.eventId())).isEqualTo(15L - 3L * i);
        }
    }

    @Test
    void unitMismatchCannotBeHiddenByOmittingDeclarations() throws Exception {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                release(1,policy("amount + membershipHours"),Instant.EPOCH))
                .hasMessageContaining("units");
    }

    @Test
    void observationsCannotBeReinterpretedUnderAnotherUnit() throws Exception {
        var spec = policy("balance / price");
        var facts = spec.putArray("facts");
        facts.addObject().put("name","balance").put("version",1).put("type","NUMBER")
                .put("source","live").put("field","funds").put("unit","VND").put("maxAgeSeconds",900);
        facts.addObject().put("name","price").put("version",1).put("type","NUMBER")
                .put("expression","100").put("unit","VND");
        release(2, spec, Instant.EPOCH);
        var event = cardSpend("wrong-unit", 10000);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        db.update("insert into policy_fact(program_id,customer_id,source,observed_at,fields) values (2,?,'live',?,'{\"funds\":500}')",
                CUSTOMER, java.sql.Timestamp.from(event.occurredAt()));
        var member = new MemberRef(42L,2L,"ACTIVE",null);
        engine.process(event,member);
        assertThat(postedGrants()).isZero();
        assertThat(db.queryForObject("select state from policy_decision where event_id='wrong-unit'",String.class))
                .isEqualTo("WAITING_FACTS");
    }

    @Test
    void frozenProgramsSurviveAnOfflineFeedAndAnIncompleteRevision() throws Exception {
        var at = Instant.parse("2026-05-30T10:00:00Z");
        release(1, policy("100").put("limit", 100), at);
        var second = policy("score").put("limit", 300);
        second.putArray("facts").addObject().put("name","score").put("type","NUMBER").put("version",1)
                .put("source","live").put("field","rating").put("maxAgeSeconds",900);
        var original = release(2, second, at);
        release(3, policy("200").put("limit", 200), at);
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("""
                [{"memberId":41,"programId":1,"status":"ACTIVE"},{"memberId":42,"programId":2,"status":"ACTIVE"},
                 {"memberId":43,"programId":3,"status":"ACTIVE"}]""")));
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        var message = mapper.writeValueAsString(new EarnEvent("three", "v1", at, 1, CUSTOMER, "CARD_SPEND",
                Map.of("amount", 10000, "currency", "USD", "score", 999)));
        java.util.function.Supplier<com.github.tomakehurst.wiremock.client.MappingBuilder> feed =
                () -> get(urlPathEqualTo("/rating")).withHeader("X-Service-Key", equalTo("feed-test"))
                .withQueryParam("programId",equalTo("2")).withQueryParam("at",equalTo(at.toString()));
        CORE.stubFor(feed.get().willReturn(aResponse().withStatus(503)));
        listener.onEarnEvent(message);
        listener.onEarnEvent(message);
        assertThat(replayStore.resolution("three")).isEqualTo("PLANNED");
        assertThat(postedGrants()).isEqualTo(2);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        String grants = "select result->'grants'->>'a' from policy_decision where event_id='three' order by program_id";
        assertThat(db.queryForList(grants, String.class)).containsExactly("100", null, "200");
        release(2, policy("999").put("previousRuleId",original.getRuleId()), at.plusSeconds(1));
        for (var stale : List.of(at.minusSeconds(901),at.plusSeconds(1))) {
            CORE.stubFor(feed.get().willReturn(okJson("""
                    {"customerId":999,"observedAt":"%s","fields":{"rating":290}}""".formatted(stale))));
            listener.onEarnEvent(message);
            assertThat(postedGrants()).isEqualTo(2);
        }
        CORE.stubFor(feed.get().willReturn(okJson("""
                {"customerId":999,"observedAt":"%s","fields":{"rating":150}}""".formatted(at.minusSeconds(900)))));
        // Model a worker that has a different local release than the frozen program plan.
        db.update("update earning_rule set version=2 where rule_id=?", original.getRuleId());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.onEarnEvent(message))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("revision");
        assertThat(postedGrants()).isEqualTo(2);
        db.update("update earning_rule set version=1 where rule_id=?", original.getRuleId());
        CORE.stubFor(feed.get().willReturn(aResponse().withStatus(503)));
        listener.onEarnEvent(message);
        listener.onEarnEvent(message);
        assertThat(db.queryForList(grants, String.class)).containsExactly("100", "150", "200");
        assertThat(replayStore.resolution("three")).isEqualTo("TARGETS");
        assertThat(postedGrants()).isEqualTo(3);
        assertThat(idempotency.count()).isEqualTo(3);
        listener.onEarnEvent(message.replace("three","same-period"));
        assertThat(postedGrants()).isEqualTo(4);
        assertThat(db.queryForList(grants.replace("three","same-period"), String.class)).containsExactly(null,"150",null);
    }

    private long award(String id, Instant at, int amount) {
        return engine.process(new EarnEvent(id, "v1", at, 1, CUSTOMER, "CARD_SPEND",
                Map.of("amount", amount, "currency", "USD")), MEMBER_REF).totalRedeemableDelta();
    }

    @Test
    void bothOccurrencesOfTheSameLocalTimeChooseOnlyTheirOwnRevision() throws Exception {
        var zone = java.time.ZoneId.of("America/New_York");
        var repeated = java.time.LocalDateTime.of(2026, 11, 1, 1, 30).atZone(zone);
        var first = repeated.withEarlierOffsetAtOverlap().toInstant();
        var second = repeated.withLaterOffsetAtOverlap().toInstant();
        assertThat(first.plusSeconds(3600)).isEqualTo(second);
        var before = release(1, policy("50"), first);
        release(1, policy("70").put("previousRuleId",before.getRuleId()),second);
        assertThat(award("first-hour", first, 1)).isEqualTo(50);
        assertThat(award("before", second.minusNanos(1000), 1)).isEqualTo(50);
        assertThat(award("at", second, 1)).isEqualTo(70);
        assertThat(award("after", second.plusNanos(1000), 1)).isEqualTo(70);
        assertThat(postedGrants()).isEqualTo(4);
    }

    @Test
    void onlyAnApprovedResetCanDiscardSpentCapacity() throws Exception {
        var at = Instant.parse("2026-05-30T11:00:00Z");
        var initial = release(1, policy("amount").put("limit",1000).put("window","MONTH"), at);
        assertThat(award("spent", at, 800)).isEqualTo(800);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                release(1, policy("amount").put("window","DAY").put("limit",1000)
                        .put("previousRuleId",initial.getRuleId()), at.plusSeconds(1)))
                .hasMessageContaining("reset");
        var lower = release(1, policy("amount").put("window","MONTH").put("limit",500)
                .put("previousRuleId",initial.getRuleId()), at.plusSeconds(1));
        assertThat(award("lower", at.plusSeconds(1), 1000)).isZero();
        var raise = release(1, policy("amount").put("window","MONTH").put("limit",1500)
                .put("previousRuleId",lower.getRuleId()), at.plusSeconds(2));
        assertThat(award("higher", at.plusSeconds(2), 1000)).isEqualTo(700);
        var reset = registry.createRule("maker", PROGRAM, cardSpendSourceId(), policy("amount").put("window","MONTH")
                .put("limit",500).put("reset",true).put("previousRuleId",raise.getRuleId()), at.plusSeconds(3),null,null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                registry.transitionStatus("maker", reset.getRuleId(), RuleStatus.ACTIVE, "unverified"))
                .hasMessageContaining("approval");
        assertThat(award("unapproved",at.plusSeconds(3),1000)).isZero();
        registry.transitionStatus("checker",reset.getRuleId(),RuleStatus.ACTIVE,"verified",51L,1);
        assertThat(award("approved",at.plusSeconds(4),1000)).isEqualTo(500);
        registry.transitionStatus("checker",reset.getRuleId(),RuleStatus.ACTIVE,"verified",51L,1);
        assertThat(award("again",at.plusSeconds(5),1000)).isZero();
        assertThat(postedGrants()).isEqualTo(3);
    }

    @Test
    void exclusiveOffersMustBeProvablyDisjointBeforeRelease() throws Exception {
        var spec = policy("100");
        spec.withObject("/groups").put("base","EXCLUSIVE");
        var rows = spec.withArray("/benefits");
        var first = (com.fasterxml.jackson.databind.node.ObjectNode) rows.get(0);
        var other = first.deepCopy().put("key","b").put("points","200");
        rows.add(other);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> release(1,spec,Instant.EPOCH))
                .hasMessageContaining("priority");
        first.put("when","amount >= 10").put("maxUses",1);
        other.put("priority",1).put("when","amount <= 10");
        var at = Instant.parse("2026-05-30T10:00:00Z");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> release(1,spec,at)).hasMessageContaining("EXCLUSIVE");
        assertThat(ruleRepo.findByProgramIdAndStatus(1L,RuleStatus.ACTIVE)).isEmpty();
        other.put("when","amount < 10");
        release(1,spec,at);
        assertThat(award("ten",at,10)).isEqualTo(100);
        assertThat(award("ten",at,10)).isZero();
        assertThat(award("again",at,10)).isZero();
        assertThat(award("nine",at,9)).isEqualTo(200);
        assertThat(postedGrants()).isEqualTo(2);
    }

    @Test
    void unitsMustAgreeAcrossConnectorsDerivedFactsAndPointFormulas() throws Exception {
        var spec = policy("average / price").put("amountCurrency","VND");
        var facts = spec.putArray("facts");
        var observed = facts.addObject().put("name","balance").put("version",1).put("type","NUMBER")
                .put("source","live").put("field","funds").put("unit","VND").put("maxAgeSeconds",900);
        var average = facts.addObject().put("name","average").put("version",1).put("type","NUMBER")
                .put("expression","(balance + amount) / 2").put("unit","VND");
        facts.addObject().put("name","price").put("version",1).put("type","NUMBER").put("expression","100").put("unit","VND");
        var sample = Map.of("facts",Map.of("balance",10000,"amount",20000,"currency","VND"));
        java.util.function.Supplier<Object> request = () ->
                Map.of("policy",mapper.convertValue(spec, Map.class),"samples",List.of(sample));
        String url = "/programs/2/policies/simulate";
        var report = new StringBuilder();
        assertThat(statusOf(url,request.get(),report)[0]).as(report.toString()).isEqualTo(200);
        assertThat(mapper.readTree(report.toString()).path("totalRedeemable").asInt()).isEqualTo(150);
        for (var formula : List.of("balance + membershipHours","average + 1","amount ** 2","balance + price * amount")) {
            average.put("expression",formula);
            assertThat(statusOf(url,request.get(),new StringBuilder())[0]).as(formula).isEqualTo(400);
        }
        average.put("expression","amount");
        observed.put("unit","USD");
        assertThat(statusOf(url,request.get(),new StringBuilder())[0]).isEqualTo(400);
        observed.put("unit","VND");
        average.put("unit","USD");
        assertThat(statusOf(url,request.get(),new StringBuilder())[0]).isEqualTo(400);
        average.put("unit","VND");
        ((com.fasterxml.jackson.databind.node.ObjectNode) spec.at("/benefits/0")).put("points","balance");
        assertThat(statusOf(url,request.get(),new StringBuilder())[0]).isEqualTo(400);
    }

    @Test
    void programLocksApplyToCampaignsAndOnlyOneProgramCanLookBack() throws Exception {
        var at = Instant.parse("2026-05-30T00:00:00Z");
        release(1,policy("100").put("lookbackHours",24),at);
        release(2,policy("200"),at);
        var forbidden = policy("200").put("lookbackHours",1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                registry.createRule("maker",2,cardSpendSourceId(),forbidden,at,null,98L))
                .hasMessageContaining("locked");
        var locked = policy("200").put("restoreCap",true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                registry.createRule("maker",2,cardSpendSourceId(),locked,at,null,98L))
                .hasMessageContaining("locked");
        CORE.stubFor(get(urlPathEqualTo("/members/earn-targets")).willReturn(okJson("[]")));
        CORE.stubFor(get(urlPathEqualTo("/members/enrollment")).withQueryParam("programId",equalTo("1"))
                .willReturn(okJson("""
                        {"prior":"FIRST","member":{"memberId":41,"programId":1,"status":"ACTIVE",
                         "activeSince":"2026-05-31T00:00:00Z"}}""")));
        var listener = new io.github.batnam.loyalty.earning.consume.EarnEventConsumer(
                mapper, replayStore, resolver, engine, props, true);
        listener.onEarnEvent(mapper.writeValueAsString(new EarnEvent("only-one","v1",at,1,CUSTOMER,
                "CARD_SPEND", Map.of("amount",100,"currency","USD"))));
        assertThat(idempotency.findByEventIdOrderByProgramId("only-one")).singleElement()
                .satisfies(item -> assertThat(item.getProgramId()).isOne());
        assertThat(postedGrants()).isOne();
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void approvedHistoryFloorProtectsDecisionsAndRejectsUnsafeSuccessors() throws Exception {
        var at = Instant.parse("2026-05-30T10:00:00Z");
        var active = release(1,policy("100").put("historyDays",90),at);
        assertThat(award("protected-history",at,1000)).isEqualTo(100);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        assertThat(db.queryForObject("""
                select retain_until >= evaluated_at + interval '90 days'
                from policy_decision where event_id='protected-history'""",Boolean.class)).isTrue();
        for (var draft : List.of(policy("900").put("historyDays",29), policy("900").put("maxTokens",257),
                policy("900").put("historyDays",30).put("lateHours",900))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> release(1,
                    draft.put("previousRuleId",active.getRuleId()), at.plusSeconds(1)))
                    .isInstanceOf(io.github.batnam.loyalty.earning.error.EarningException.class);
        }
        assertThat(award("after-rejection",at.plusSeconds(2),1000)).isEqualTo(100);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                db.update("delete from policy_decision where event_id='protected-history'"))
                .hasStackTraceContaining("retention");
    }

    @Test
    void rejectedModuleApprovalLeavesOnlyScopedAuditEvidence() throws Exception {
        String digest = "a".repeat(64);
        var db = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        db.update("insert into bank_module values ('lab','merchant',1,?,'{}','maker',2)", digest);
        db.update("insert into module_access(bank,digest,program_id,state) values ('lab',?,1,'SUBMITTED')", digest);
        int status = http.post().uri("/programs/1/modules/APPROVE")
                .header("X-Service-Key", "module-test").header("X-Actor-Id", "maker")
                .body(Map.of("id", "merchant", "version", 1, "digest", digest, "reason", "PRIVATE_NOTE"))
                .exchange((request, response) -> response.getStatusCode().value());
        assertThat(status).isEqualTo(403);
        assertThat(db.queryForObject("select state from module_access where digest=?", String.class, digest))
                .isEqualTo("SUBMITTED");
        var rows = db.queryForList("""
                select after_json from earning_audit_log where action='ModuleBlocked'
                and entity_id=? and actor_keycloak_id='maker'
                """, String.class, digest);
        assertThat(rows).hasSize(1);
        assertThat(mapper.readTree(rows.getFirst())).isEqualTo(mapper.valueToTree(
                Map.of("program", 1, "operation", "APPROVE", "reason", "MODULE_FORBIDDEN")));
    }

    @Test
    void concurrentAuditWritersFollowTheLastCommittedEntry(
            @Autowired io.github.batnam.loyalty.earning.audit.AuditLogWriter audit,
            @Autowired org.springframework.transaction.support.TransactionOperations tx,
            @Autowired org.springframework.jdbc.core.JdbcTemplate db) throws Exception {
        db.execute("create schema audit_race");
        db.execute("create table audit_race.earning_audit_log (like earning_audit_log including all)");
        var start = new java.util.concurrent.CyclicBarrier(6);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(6)) {
            var writes = java.util.stream.IntStream.range(0, 6).mapToObj(i -> pool.submit(() -> {
                start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                tx.executeWithoutResult(status -> {
                    db.execute("set local search_path to audit_race");
                    audit.record("writer", "test", "draft", Integer.toString(i), null, null);
                    if (i == 0) status.setRollbackOnly();
                });
                return i;
            })).toList();
            for (var write : writes) write.get(15, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertThat(db.queryForList("""
                select prev_hash = lag(row_hash, 1, '') over (order by audit_id) and entity_id <> '0'
                from audit_race.earning_audit_log
                """, Boolean.class)).hasSize(5).containsOnly(true);
    }
}
