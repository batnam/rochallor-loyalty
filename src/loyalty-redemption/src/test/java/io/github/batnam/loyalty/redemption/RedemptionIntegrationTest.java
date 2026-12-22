package io.github.batnam.loyalty.redemption;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import io.github.batnam.loyalty.redemption.config.RedemptionProperties;
import io.github.batnam.loyalty.redemption.error.RedemptionException;
import io.github.batnam.loyalty.redemption.fulfil.PartnerOutcome;
import io.github.batnam.loyalty.redemption.saga.RedemptionOrchestrator;
import io.github.batnam.loyalty.redemption.outbox.OutboxRelay;
import io.github.batnam.loyalty.redemption.outbox.OutboxEntry;
import io.github.batnam.loyalty.redemption.outbox.OutboxRepository;
import io.github.batnam.loyalty.redemption.reward.Reward;
import io.github.batnam.loyalty.redemption.reward.RewardCatalogue;
import io.github.batnam.loyalty.redemption.reward.RewardEligibilityRepository;
import io.github.batnam.loyalty.redemption.reward.RewardInventoryRepository;
import io.github.batnam.loyalty.redemption.reward.RewardRepository;
import io.github.batnam.loyalty.redemption.reward.RewardStatus;
import io.github.batnam.loyalty.redemption.saga.CashbackRecovery;
import io.github.batnam.loyalty.redemption.saga.RedemptionIdempotencyRepository;
import io.github.batnam.loyalty.redemption.saga.SagaRepository;
import io.github.batnam.loyalty.redemption.saga.SagaStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Map;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.testcontainers.DockerClientFactory.instance;

/**
 * End-to-end loyalty-redemption test against real Postgres + Kafka (Testcontainers) with all outbound
 * dependencies (loyalty-core Reservation API, Payment Hub, 3rd-party voucher provider) stubbed by one
 * WireMock server. Exercises the two-phase Saga over REST: sync Cashback (reserve→commit→outbox),
 * eligibility reject (409), insufficient-balance from core (409 + inventory restore), the async
 * 3rd-party-voucher path (202 → resume via Kafka → COMMITTED), idempotent submit replay, reward CRUD +
 * approval gate, and inventory exhaustion (atomic conditional decrement). Skipped when Docker is absent.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class RedemptionIntegrationTest {

    private static final long PROGRAM = 1L;
    private static final long MEMBER = 42L;
    private static final long CUSTOMER = 42L;
    private static final String ACCOUNT = "0011000123";
    private static final long RESERVATION = 555L;

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @Container
    static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    // One WireMock stands in for core + Payment Hub + voucher partner (distinct paths, no conflict).
    static final WireMockServer STUBS = new WireMockServer(options().dynamicPort());

    static {
        STUBS.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("redemption.cashback.account-key", () -> "integration-tests-only");
        registry.add("redemption.core.base-url", STUBS::baseUrl);
        registry.add("redemption.payment-hub.base-url", STUBS::baseUrl);
        registry.add("redemption.voucher-partner.base-url", STUBS::baseUrl);
        registry.add("redemption.voucher-partner.lookup-enabled", () -> "true");
        registry.add("redemption.campaign.base-url", STUBS::baseUrl);
    }

    @BeforeAll
    static void requireDocker() {
        assumeTrue(instance().isDockerAvailable(), "Docker not available — skipping Testcontainers IT");
    }

    @Autowired RewardCatalogue catalogue;
    @Autowired RedemptionOrchestrator orchestrator;
    @Autowired SagaRepository sagas;
    @Autowired CashbackRecovery recovery;
    @Autowired JdbcTemplate db;
    @Autowired RedemptionIdempotencyRepository idempotency;
    @Autowired OutboxRepository outbox;
    @Autowired RedemptionProperties properties;

    @Autowired RewardRepository rewards;
    @Autowired RewardInventoryRepository inventories;
    @Autowired RewardEligibilityRepository eligibilities;
    @Autowired KafkaTemplate<String, String> template;
    @Autowired ObjectMapper mapper;
    @Autowired Environment env;

    private RestClient http;

    @BeforeEach
    void setUp() {
        // engine writes commit, so clear mutable state between tests (audit log is insert-only; reward_type
        // is seeded — both left intact). Order respects FKs.
        db.update("delete from voucher_inbox");
        db.update("delete from voucher_workflow");
        idempotency.deleteAll();
        sagas.deleteAll();
        outbox.deleteAll();
        inventories.deleteAll();
        eligibilities.deleteAll();
        rewards.deleteAll();

        http = RestClient.create("http://localhost:" + env.getProperty("local.server.port"));

        STUBS.resetAll();
        // core: projection (rich balance), reserve (HELD), commit (Redeemed entry), release (bodiless).
        stubProjection(1_000_000);
        STUBS.stubFor(post(urlEqualTo("/reservations")).willReturn(okJson("""
                {"reservationId":%d,"memberId":%d,"programId":%d,"points":5000,"status":"HELD",
                 "externalRef":null,"expiresAt":"%s"}""".formatted(RESERVATION, MEMBER, PROGRAM, java.time.Instant.now().plusSeconds(60)))
                .withStatus(201)));
        STUBS.stubFor(post(urlEqualTo("/reservations/cashback")).willReturn(okJson("""
                {"reservationId":%d,"memberId":%d,"programId":%d,"points":5000,"status":"RECONCILING"}"""
                .formatted(RESERVATION, MEMBER, PROGRAM)).withStatus(201)));
        STUBS.stubFor(post(urlPathMatching("/reservations/\\d+/commit")).willReturn(okJson("""
                {"reservationId":%d,"memberId":%d,"programId":%d,"points":5000,"status":"COMMITTED",
                 "externalRef":null,"expiresAt":"2026-05-30T10:15:00Z","ledgerEntryId":900}"""
                .formatted(RESERVATION, MEMBER, PROGRAM)).withStatus(200)));
        STUBS.stubFor(post(urlPathMatching("/reservations/\\d+/release")).willReturn(aResponse().withStatus(200)));
        // Payment Hub + voucher partner.
        STUBS.stubFor(post(urlEqualTo("/disbursements")).willReturn(okJson("{\"externalRef\":\"PH-TXN-1\"}")));
        STUBS.stubFor(post(urlEqualTo("/provision")).willReturn(okJson("{\"externalRef\":\"VP-REF-1\"}").withStatus(202)));
    }

    private void stubProjection(long redeemableBalance) {
        STUBS.stubFor(get(urlPathMatching("/members/\\d+/programs/\\d+/projection")).willReturn(okJson("""
                {"memberId":%d,"programId":%d,"redeemableBalance":%d,"qualifyingBalance":0,
                 "tierCode":"GOLD","status":"ACTIVE","asOf":"2026-05-30T10:00:00Z"}"""
                .formatted(MEMBER, PROGRAM, redeemableBalance))));
    }

    // --- helpers -------------------------------------------------------------

    private long activeReward(String typeCode, long cost, String paramsJson, Long inventoryTotal) {
        try {
            Reward r = catalogue.createReward("op", PROGRAM, typeCode, typeCode + " reward", cost,
                    mapper.readValue(paramsJson, Object.class), null, inventoryTotal);
            catalogue.updateReward("op", r.getRewardId(), RewardStatus.ACTIVE, null, "BEP-APV-1");
            return r.getRewardId();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** POST JSON with optional headers; capture [status] and append body to {@code out} (no throw on 4xx/5xx). */
    private int postJson(String uri, Object body, Map<String, String> headers, StringBuilder out) {
        return http.post().uri(uri).contentType(MediaType.APPLICATION_JSON)
                .headers(h -> headers.forEach(h::add))
                .body(body)
                .exchange((req, res) -> {
                    out.append(new String(res.getBody().readAllBytes()));
                    return res.getStatusCode().value();
                });
    }

    private int patch(String uri, Object body, StringBuilder out) {
        return http.patch().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange((req, res) -> {
                    out.append(new String(res.getBody().readAllBytes()));
                    return res.getStatusCode().value();
                });
    }

    private Map<String, Object> redemption(long rewardId) {
        return Map.of("memberId", MEMBER, "customerId", CUSTOMER, "accountNumber", ACCOUNT,
                "programId", PROGRAM, "rewardId", rewardId);
    }

    private int reserveCalls() {
        return STUBS.findAll(postRequestedFor(urlPathMatching("/reservations(/cashback)?"))).size();
    }

    @Test
    @Transactional
    @SuppressWarnings("unchecked")
    void outboxRequiresBrokerAcknowledgement() {
        KafkaTemplate<String, String> broker = mock(KafkaTemplate.class);
        OutboxRelay relay = new OutboxRelay(outbox, broker, mapper, properties);
        var row = outbox.save(OutboxEntry.pending("Redemption", "RedemptionCompleted", "test", "key", "{}"));
        when(broker.send("test", "key", "{}"))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("offline")))
                .thenReturn(CompletableFuture.completedFuture(null));
        assertThatThrownBy(relay::drain).hasRootCauseMessage("offline");
        assertThat(row.getStatus()).isEqualTo(OutboxEntry.Status.PENDING);
        relay.drain();
        assertThat(row.getStatus()).isEqualTo(OutboxEntry.Status.SENT);
    }

    private OutboxEntry outboxOf(String eventType) {
        return outbox.findAll().stream().filter(o -> o.getEventType().equals(eventType)).findFirst()
                .orElseThrow(() -> new AssertionError("no " + eventType + " outbox row"));
    }

    // --- tests ---------------------------------------------------------------

    @Test
    void syncCashbackRedemptionReservesCommitsAndEmitsCompleted() {
        long rewardId = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", null);

        StringBuilder body = new StringBuilder();
        int status = postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "k-1"), body);

        assertThat(status).isEqualTo(200);
        assertThat(body.toString()).contains("\"status\":\"COMMITTED\"").contains("\"ledgerEntryId\":900");
        // Payment Hub is addressed by CIF + CASA, never by Loyalty's memberId.
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/disbursements"))
                .withRequestBody(equalToJson(
                        "{\"customerId\":" + CUSTOMER + ",\"accountNumber\":\"" + ACCOUNT + "\"}",
                        true, true)))).hasSize(1);
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/commit")))).hasSize(1);
        assertThat(outboxOf("RedemptionCompleted").getPayload()).contains("\"externalRef\":\"PH-TXN-1\"");
    }

    @Test
    void partialBankEvidenceCannotSettlePoints() {
        STUBS.stubFor(post(urlEqualTo("/disbursements"))
                .willReturn(okJson("{\"status\":\"PAID\",\"externalRef\":\"x\"}")));
        long reward = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", 1L);
        StringBuilder body = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(reward), Map.of("Idempotency-Key", "hybrid"), body))
                .isEqualTo(202);
        assertThat(body.toString()).contains("RECONCILING");
    }

    @Test
    void cashbackFenceRequiresConfirmationBeforeRestoringAnUnsentOrder() throws Exception {
        long reward = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", 1L);
        var key = Map.of("Idempotency-Key", "lost-before-core");
        STUBS.stubFor(post(urlEqualTo("/reservations/cashback")).willReturn(aResponse().withStatus(503)));
        assertThat(postJson("/redemptions", redemption(reward), key, new StringBuilder())).isEqualTo(202);
        var intent = sagas.findAll().getFirst();
        String order = intent.getCashback().id();
        var fence = urlEqualTo("/reservations/cashback/" + order + "/fence");
        for (var unresolved : List.of(aResponse().withStatus(404),
                okJson("{\"orderId\":\"other\",\"status\":\"FENCED\"}"))) {
            STUBS.stubFor(post(fence).willReturn(unresolved));
            db.update("update redemption_saga set next_check=now() where reward_id=?", reward);
            recovery.reconcile();
            assertThat(sagas.findById(intent.getSagaId()).orElseThrow().getStatus()).isEqualTo(SagaStatus.RESERVED);
            assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isZero();
            assertThat(outbox.count()).isZero();
        }
        STUBS.stubFor(post(fence).willReturn(okJson("""
                {"orderId":"%s","status":"FENCED","reservation":null}
                """.formatted(order))));
        db.update("update redemption_saga set check_count=10,next_check=null where reward_id=?", reward);
        assertThat(retryExhaustedCashbackMigration()).isOne();
        CompletableFuture.allOf(CompletableFuture.runAsync(recovery::reconcile),
                CompletableFuture.runAsync(recovery::reconcile)).join();
        var replay = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(reward), key, replay)).isEqualTo(200);
        assertThat(mapper(replay).path("status").asText()).isEqualTo("FAILED");
        assertThat(mapper(replay).path("redemptionId").asLong()).isEqualTo(intent.getSagaId());
        var failed = sagas.findById(intent.getSagaId()).orElseThrow();
        assertThat(failed.getFailureReason()).isEqualTo("CANCELLED_BEFORE_PAYOUT");
        assertThat(failed.getCashback().nextCheck()).isNull();
        assertThat(failed.getReservationId()).isNull();
        assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isOne();
        assertThat(outbox.count()).isOne();
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/disbursements")))).isEmpty();
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/(commit|release)")))).isEmpty();
        assertThat(reserveCalls()).isOne();
    }

    private int retryExhaustedCashbackMigration() throws java.io.IOException {
        var resource = new org.springframework.core.io.ClassPathResource("db/migration/V12__retry_unreserved_cashback.sql");
        return db.update(resource.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void cashbackFenceReturnsExistingHoldAndDelayedCreatorCannotPayAfterCancellation() throws Exception {
        long reward = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", 1L);
        String hold = """
                {"reservationId":555,"memberId":42,"programId":1,"points":5000,"status":"RECONCILING"}
                """;
        STUBS.stubFor(post(urlEqualTo("/reservations/cashback")).willReturn(okJson(hold).withFixedDelay(1500)));
        var sending = CompletableFuture.supplyAsync(() -> postJson("/redemptions", redemption(reward),
                Map.of("Idempotency-Key", "delayed-cashback"), new StringBuilder()));
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (sagas.count() == 0 && System.nanoTime() < until) Thread.sleep(10);
        var intent = sagas.findAll().getFirst();
        String order = intent.getCashback().id();
        var fence = urlEqualTo("/reservations/cashback/" + order + "/fence");
        STUBS.stubFor(post(fence).willReturn(okJson("""
                {"orderId":"%s","status":"EXISTS","reservation":%s}
                """.formatted(order, hold))));
        var release = urlEqualTo("/reservations/555/release");
        STUBS.stubFor(post(release).willReturn(aResponse().withStatus(503)));
        db.update("update redemption_saga set next_check=now() where reward_id=?", reward);
        recovery.reconcile();
        assertThat(sending.get(7, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(202);
        assertThat(sagas.findById(intent.getSagaId()).orElseThrow().getStatus()).isEqualTo(SagaStatus.RECONCILING);
        assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isZero();
        STUBS.stubFor(post(release).willReturn(okJson(hold.replace("RECONCILING", "RELEASED"))));
        db.update("update redemption_saga set next_check=now() where reward_id=?", reward);
        recovery.reconcile();
        var failed = sagas.findById(intent.getSagaId()).orElseThrow();
        assertThat(failed.getFailureReason()).isEqualTo("CANCELLED_BEFORE_PAYOUT");
        assertThat(failed.getReservationId()).isEqualTo(RESERVATION);
        assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isOne();
        assertThat(outbox.count()).isOne();
        assertThat(STUBS.findAll(postRequestedFor(fence))).hasSize(1);
        assertThat(STUBS.findAll(postRequestedFor(release))).hasSize(2);
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/disbursements")))).isEmpty();
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/reservations/555/commit")))).isEmpty();
    }

    @Test
    void twoRecoveryWorkersSettleOnceDespiteAnAbandonedSchedulerLock() throws Exception {
        long reward = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", 1L);
        var commit = urlEqualTo("/reservations/" + RESERVATION + "/commit");
        var unavailable = STUBS.stubFor(post(commit).willReturn(aResponse().withStatus(503)));
        assertThat(postJson("/redemptions", redemption(reward), Map.of("Idempotency-Key", "recover"),
                new StringBuilder())).isEqualTo(202);
        STUBS.removeStub(unavailable);
        db.update("update redemption_saga set next_check=null where reward_id=?", reward);
        assertThat(retryExhaustedCashbackMigration()).isZero();

        // A prior deployment died after taking its five-minute batch lock.
        db.update("""
                insert into shedlock(name, lock_until, locked_at, locked_by)
                values ('cashbackRecovery', now() + interval '5 minutes', now(), 'stopped')
                on conflict(name) do update set lock_until=excluded.lock_until, locked_by=excluded.locked_by
                """);
        db.update("update redemption_saga set next_check=now()-interval '1 second' where reward_id=?", reward);
        CompletableFuture.allOf(CompletableFuture.runAsync(recovery::reconcile),
                CompletableFuture.runAsync(recovery::reconcile)).join();

        long id = sagas.findAll().getFirst().getSagaId();
        assertThat(awaitSagaStatus(id)).isEqualTo(SagaStatus.COMMITTED);
        assertThat(sagas.findById(id).orElseThrow().getCashback().checkCount()).isOne();
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/disbursements")))).hasSize(1);
        assertThat(STUBS.findAll(postRequestedFor(commit))).hasSize(2);
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/cashback/.+/fence")))).isEmpty();
        assertThat(outbox.count()).isOne();
    }

    @Test
    void lostDrawingReserveResponseIsRecoveredBeforeSubmittingAnyEntry() {
        long reward = activeReward("SWEEPSTAKES", 5000, "{\"drawingId\":77}", 1L);
        STUBS.stubFor(post(urlEqualTo("/reservations")).willReturn(okJson("{}").withStatus(503)));
        var result = orchestrator.submit(MEMBER, CUSTOMER, ACCOUNT, PROGRAM, reward, "draw-lost", null, false, null);
        assertThat(result.status()).isEqualTo(SagaStatus.RESERVED);
        STUBS.stubFor(post(urlEqualTo("/reservations")).willReturn(okJson("""
                {"reservationId":555,"memberId":42,"programId":1,"points":5000,"status":"RELEASED"}
                """)));
        assertThatThrownBy(() -> orchestrator.dispatchDrawing(result.sagaId()))
                .isInstanceOf(RedemptionException.class);
        var failed = sagas.findById(result.sagaId()).orElseThrow();
        assertThat(failed.getReservationId()).isEqualTo(555);
        assertThat(failed.getStatus()).isEqualTo(SagaStatus.FAILED);
        assertThat(failed.getDrawingParams()).isNull();
        STUBS.verify(0, postRequestedFor(urlEqualTo("/drawings/77/entries")));
    }

    @Test
    void drawingDoesNotConfirmWithoutAValidDebitReceipt() {
        long reward = activeReward("SWEEPSTAKES", 5000, "{\"drawingId\":77}", 1L);
        String path = "/drawings/77/entries";
        STUBS.stubFor(post(urlEqualTo(path)).willReturn(okJson("""
                {"entryId":101,"drawingId":77,"memberId":42}
                """)));
        STUBS.stubFor(post(urlEqualTo("/reservations/555/commit")).willReturn(okJson("""
                {"reservationId":555,"memberId":42,"programId":1,"points":5000,"status":"COMMITTED","ledgerEntryId":null}
                """)));
        var result = orchestrator.submit(MEMBER, CUSTOMER, ACCOUNT, PROGRAM, reward, "draw-invalid", null, false, null);
        assertThat(result.status()).isEqualTo(SagaStatus.FULFILLING);
        STUBS.verify(1, postRequestedFor(urlEqualTo("/reservations/555/commit")));
        STUBS.verify(0, postRequestedFor(urlEqualTo(path + "/settle")));
        STUBS.verify(0, postRequestedFor(urlEqualTo("/reservations/555/release")));
    }

    @Test
    void ambiguousDrawingResponseKeepsItsHoldAndReusesTheSameEntryKey() {
        long reward = activeReward("SWEEPSTAKES", 5000, "{\"drawingId\":77}", 1L);
        String path = "/drawings/77/entries";
        STUBS.stubFor(post(urlEqualTo(path)).willReturn(okJson("{}").withStatus(503)));
        var pending = orchestrator.submit(MEMBER, CUSTOMER, ACCOUNT, PROGRAM, reward, "draw-1", null, false, null);
        assertThat(pending.status()).isEqualTo(SagaStatus.FULFILLING);
        STUBS.verify(0, postRequestedFor(urlEqualTo("/reservations/555/release")));
        STUBS.stubFor(post(urlEqualTo(path)).willReturn(okJson("""
                {"entryId":101,"drawingId":77,"memberId":42}
                """)));
        STUBS.stubFor(post(urlEqualTo(path + "/settle")).willReturn(okJson("{}").withStatus(503)));
        orchestrator.dispatchDrawing(pending.sagaId());
        assertThat(sagas.findById(pending.sagaId()).orElseThrow().getStatus()).isEqualTo(SagaStatus.COMMITTED);
        STUBS.stubFor(post(urlEqualTo(path + "/settle")).willReturn(okJson("{}").withStatus(204)));
        orchestrator.dispatchDrawing(pending.sagaId());
        var attempts = STUBS.findAll(postRequestedFor(urlEqualTo(path)));
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).getBodyAsString()).isEqualTo(attempts.get(1).getBodyAsString());
        STUBS.verify(1, postRequestedFor(urlEqualTo("/reservations/555/commit")));
        STUBS.verify(2, postRequestedFor(urlEqualTo(path + "/settle")));
    }

    @Test
    void eligibilityRejectReturns409WithoutReserving() {
        stubProjection(100);   // below the 5000 cost
        long rewardId = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", null);

        StringBuilder body = new StringBuilder();
        int status = postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "k-2"), body);

        assertThat(status).isEqualTo(409);
        assertThat(body.toString()).contains("INSUFFICIENT_BALANCE");
        assertThat(reserveCalls()).isZero();
    }

    @Test
    void pausingForRepricingRequiresTheCurrentRevisionAndFreshApproval() throws Exception {
        long id = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", 2L);
        String path = "/rewards/" + id;
        var pause = Map.of("status","DRAFT","pointCost",7000,"expectedVersion",1);
        var result = new StringBuilder();
        assertThat(patch(path,pause,result)).as(result.toString()).isEqualTo(200);
        var draft = mapper.readTree(result.toString());
        assertThat(draft.path("status").asText()).isEqualTo("DRAFT");
        assertThat(draft.path("pointCost").asLong()).isEqualTo(7000);
        assertThat(draft.path("rewardRevision").asInt()).isEqualTo(2);
        assertThat(patch(path,pause,new StringBuilder())).isEqualTo(409);
        assertThat(patch(path,Map.of("status","ACTIVE"),new StringBuilder())).isEqualTo(409);
        assertThat(patch(path,Map.of("status","ACTIVE","bepApprovalRef","old",
                "expectedVersion",1,"approvalRequestId",12),new StringBuilder())).isEqualTo(409);
        assertThat(patch(path,Map.of("status","ACTIVE","bepApprovalRef","new",
                "expectedVersion",2,"approvalRequestId",13),new StringBuilder())).isEqualTo(200);
        assertThat(patch(path,pause,new StringBuilder())).isEqualTo(409);
        assertThat(catalogue.get(id).isActive()).isTrue();
        assertThat(catalogue.get(id).getRewardRevision()).isEqualTo(2);
        var old = new java.util.HashMap<>(redemption(id));
        for (int version : java.util.List.of(0,1)) {
            if (version != 0) old.put("rewardRevision",version);
            var error = new StringBuilder();
            assertThat(postJson("/redemptions",old,Map.of("Idempotency-Key","repriced-" + version),error)).isEqualTo(409);
            assertThat(error.toString()).contains("QUOTE_CHANGED");
        }
        assertThat(reserveCalls()).isZero();
        STUBS.stubFor(post(urlEqualTo("/reservations/cashback")).willReturn(okJson("""
                {"reservationId":%d,"memberId":%d,"programId":%d,"points":7000,"status":"RECONCILING"}"""
                .formatted(RESERVATION, MEMBER, PROGRAM)).withStatus(201)));
        old.put("rewardRevision",2);
        assertThat(postJson("/redemptions",old,Map.of("Idempotency-Key","confirmed"),new StringBuilder())).isEqualTo(200);
        assertThat(reserveCalls()).isOne();
    }

    @Test
    void retryOfEarlierApprovalAcknowledgesOnlyItsOriginalRevision() throws Exception {
        var reward = catalogue.createReward("op", PROGRAM, "THIRD_PARTY_VOUCHER", "Tea", 5000,
                Map.of("sku","TEA"),null,1L);
        String path = "/rewards/" + reward.getRewardId();
        var first = Map.of("status","ACTIVE","bepApprovalRef","A","expectedVersion",1,"approvalRequestId",16);
        assertThat(patch(path,first,new StringBuilder())).isEqualTo(200);
        assertThat(patch(path,Map.of("status","DRAFT","pointCost",7000,"expectedVersion",1),new StringBuilder())).isEqualTo(200);
        assertThat(patch(path,Map.of("status","ACTIVE","bepApprovalRef","B",
                "expectedVersion",2,"approvalRequestId",17),new StringBuilder())).isEqualTo(200);
        assertThat(patch(path,first,new StringBuilder())).isEqualTo(200);
        assertThat(catalogue.get(reward.getRewardId()).getActivationRequestId()).isEqualTo(17);
        assertThat(patch(path,Map.of("status","ACTIVE","bepApprovalRef","A",
                "expectedVersion",2,"approvalRequestId",16),new StringBuilder())).isEqualTo(409);
    }

    @Test
    void insufficientBalanceFromCoreReturns409AndRestoresInventory() {
        // Projection looks fine, but core rejects the reserve with 409 (authoritative). Inventory=1 must
        // be restored so it isn't leaked.
        STUBS.stubFor(post(urlEqualTo("/reservations/cashback")).willReturn(
                aResponse().withStatus(409).withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"INSUFFICIENT_BALANCE\"}")));
        long rewardId = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", 1L);

        StringBuilder body = new StringBuilder();
        int status = postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "k-3"), body);

        assertThat(status).isEqualTo(409);
        assertThat(body.toString()).contains("INSUFFICIENT_BALANCE");
        StringBuilder retry = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "k-3"), retry))
                .isEqualTo(409);
        assertThat(retry.toString()).contains("INSUFFICIENT_BALANCE");
        assertThat(outboxOf("RedemptionFailed").getPayload()).contains("ELIGIBILITY_REJECTED");
        assertThat(inventories.findById(rewardId).orElseThrow().getRemaining()).isEqualTo(1);   // restored
    }

    @Test
    void anOutstandingVoucherUsesTheMemberLimitBeforeThePartnerReplies() {
        var rules = new io.github.batnam.loyalty.redemption.elig.EligibilityRules(null, null, null, 1, 30);
        var reward = catalogue.createReward("op", PROGRAM, "THIRD_PARTY_VOUCHER", "Tea", 5000,
                Map.of("sku","TEA"), rules, 2L);
        long id = reward.getRewardId();
        catalogue.updateReward("op", id, RewardStatus.ACTIVE, null, "BEP-CAP");
        STUBS.stubFor(get(urlPathMatching("/members/.*/programs/.*/projection")).willReturn(okJson("""
                {"memberId":42,"programId":1,"redeemableBalance":20000,"qualifyingBalance":0,"status":"ACTIVE","tenureDays":30}
                """)));
        var body = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(id), Map.of("Idempotency-Key", "tea-1"), body))
                .as(body.toString()).isEqualTo(202);
        var denied = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(id), Map.of("Idempotency-Key", "tea-2"), denied))
                .isEqualTo(409);
        assertThat(denied.toString()).contains("PER_MEMBER_CAP");
        assertThat(inventories.findById(id).orElseThrow().getRemaining()).isOne();
        assertThat(reserveCalls()).isOne();
    }

    @Test
    void inventoryResizePreservesHeldAndSpentUnits() {
        long reward = activeReward("THIRD_PARTY_VOUCHER", 5000, "{}", 10L);
        db.update("""
                insert into redemption_saga(program_id,member_id,reward_id,reward_type_code,point_cost,status)
                select 1,42,?,'THIRD_PARTY_VOUCHER',5000,case when i=8 then 'FULFILLING' else 'COMMITTED' end
                from generate_series(1,8) i
                """, reward);
        db.update("update reward_inventory set remaining=2 where reward_id=?", reward);
        String uri = "/rewards/" + reward;
        assertThat(patch(uri, Map.of("inventoryTotal", 12), new StringBuilder())).isEqualTo(200);
        assertThat(patch(uri, Map.of("inventoryTotal", 12), new StringBuilder())).isEqualTo(200);
        assertThat(patch(uri, Map.of("inventoryTotal", 7), new StringBuilder())).isEqualTo(409);
        var stock = inventories.findById(reward).orElseThrow();
        assertThat(stock.getTotal()).isEqualTo(12);
        assertThat(stock.getRemaining()).isEqualTo(4);
    }

    @Test
    void firstInventoryCapCountsOutstandingVouchersAndTheirEventualRelease() {
        long reward = activeReward("THIRD_PARTY_VOUCHER", 5000, "{}", null);
        assertThat(postJson("/redemptions", redemption(reward), Map.of("Idempotency-Key", "first-cap"),
                new StringBuilder())).isEqualTo(202);
        assertThat(patch("/rewards/" + reward, Map.of("inventoryTotal", 2), new StringBuilder())).isEqualTo(200);
        assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isOne();
        orchestrator.reservationReleased(RESERVATION);
        assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isEqualTo(2);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"HELD", "RELEASED", "COMMITTED"})
    void cannotIssueOnExpiredOrSettledReservation(String status) {
        long reward = activeReward("THIRD_PARTY_VOUCHER", 5000, "{}", 1L);
        STUBS.stubFor(post(urlEqualTo("/reservations")).willReturn(okJson("""
                {"reservationId":555,"memberId":42,"programId":1,"points":5000,
                 "status":"%s","expiresAt":"2000-01-01T00:00:00Z"}""".formatted(status))));
        for (int i = 0; i < 2; i++) {
            var body = new StringBuilder();
            assertThat(postJson("/redemptions", redemption(reward), Map.of("Idempotency-Key", "stale"), body))
                    .isEqualTo(409);
            assertThat(body.toString()).contains("RESERVATION_NOT_HELD");
        }
        assertThat(reserveCalls()).isOne();
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/provision")))).isEmpty();
        assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isOne();
        assertThat(sagas.findAll()).singleElement().satisfies(s -> assertThat(s.getStatus()).isEqualTo(SagaStatus.FAILED));
    }

    @Test
    void lostCoreReplyRecoversEvenIfTheReleaseEventHasPassed() {
        long reward = activeReward("THIRD_PARTY_VOUCHER", 5000, "{}", 1L);
        STUBS.stubFor(post(urlEqualTo("/reservations")).willReturn(aResponse().withStatus(503)));
        var body = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(reward), Map.of("Idempotency-Key", "lost"), body))
                .isEqualTo(202);
        long id = mapper(body).path("redemptionId").asLong();
        assertThat(sagas.findById(id).orElseThrow().getStatus()).isEqualTo(SagaStatus.RESERVED);
        orchestrator.reservationReleased(RESERVATION);
        STUBS.stubFor(post(urlEqualTo("/reservations")).willReturn(okJson("""
                {"reservationId":555,"memberId":42,"programId":1,"points":5000,"status":"RELEASED"}""")));
        db.update("update redemption_saga set updated_at=now()-interval '1 minute' where saga_id=?", id);
        orchestrator.recoverVouchers();
        assertThat(sagas.findById(id).orElseThrow().getStatus()).isEqualTo(SagaStatus.FAILED);
        assertThat(sagas.findById(id).orElseThrow().getReservationId()).isEqualTo(RESERVATION);
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/provision")))).isEmpty();
        assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isOne();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"direct", "engine", "expired"})
    void callbackBeforePartnerResponseIsDurable(String route) throws Exception {
        String handle = "h".repeat(256);
        long reward = activeReward("THIRD_PARTY_VOUCHER", 5000, "{}", 1L);
        STUBS.stubFor(post(urlEqualTo("/provision")).willReturn(okJson("""
                {"externalRef":"%s"}""".formatted(handle)).withStatus(202).withFixedDelay(1500)));
        var request = CompletableFuture.supplyAsync(() -> postJson("/redemptions", redemption(reward),
                Map.of("Idempotency-Key", "early"), new StringBuilder()));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (db.queryForObject("select count(*) from redemption_saga where status='FULFILLING'", Integer.class) == 0
                && System.nanoTime() < deadline) Thread.sleep(10);
        long id = sagas.findAll().getFirst().getSagaId();
        if ("engine".equals(route)) db.update("""
                insert into voucher_workflow(saga_id,definition_version,instance_id) values(?,1,'engine-1')
                """, id);
        var outcome = new PartnerOutcome(true, handle, Map.of("voucherCode", "test-voucher"));
        orchestrator.resume(handle, outcome);
        orchestrator.resume(handle, outcome);
        assertThat(db.queryForObject("select count(*) from voucher_inbox where saga_id is null", Integer.class)).isOne();
        if ("expired".equals(route)) orchestrator.reservationReleased(RESERVATION);
        assertThat(request.get(8, java.util.concurrent.TimeUnit.SECONDS)).isIn(200, 202);
        if ("engine".equals(route)) {
            var ref = db.queryForObject("select reference from voucher_workflow where saga_id=? and outcome='ISSUED'",
                    java.util.UUID.class, id);
            orchestrator.settleVoucher(ref, "engine-1", true);
            orchestrator.settleVoucher(ref, "engine-1", true);
        }
        orchestrator.resume(handle, outcome);
        assertThat(db.queryForObject("select count(*) from voucher_inbox where saga_id=?", Integer.class, id)).isOne();
        var finalOrder = sagas.findById(id).orElseThrow();
        if ("expired".equals(route)) {
            assertThat(finalOrder.getStatus()).isEqualTo(SagaStatus.RELEASED);
            assertThat(finalOrder.getLateDeliveryAt()).isNotNull();
            assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isOne();
        } else {
            assertThat(finalOrder.getStatus()).isEqualTo(SagaStatus.COMMITTED);
            assertThat(finalOrder.getExternalRef()).isEqualTo("test-voucher");
            assertThat(inventories.findById(reward).orElseThrow().getRemaining()).isZero();
        }
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/reservations/555/commit"))))
                .hasSize("expired".equals(route) ? 0 : 1);
    }

    @Test
    void unknownProvisioningKeepsAStableReferenceUntilThePartnerConfirms() throws Exception {
        long reward = activeReward("THIRD_PARTY_VOUCHER", 5000, "{\"sku\":\"TEA\"}", 1L);
        STUBS.stubFor(post(urlEqualTo("/provision")).willReturn(aResponse().withStatus(503)));
        var body = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(reward), Map.of("Idempotency-Key", "unknown"), body))
                .isEqualTo(202);
        long id = mapper.readTree(body.toString()).path("redemptionId").asLong();
        String ref = "saga-" + id;
        assertThat(sagas.findById(id).orElseThrow().getExternalRef()).isEqualTo(ref);
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/release")))).isEmpty();
        STUBS.stubFor(get(urlEqualTo("/provision/" + ref)).willReturn(okJson("""
                {"externalRef":"%s","status":"READY","voucherCode":"synthetic"}
                """.formatted(ref))));
        assertThat(postJson("/reconciliation/vouchers/" + id + "/lookup", Map.of(), Map.of(), new StringBuilder()))
                .isEqualTo(200);
        assertThat(sagas.findById(id).orElseThrow().getStatus()).isEqualTo(SagaStatus.COMMITTED);
    }

    @Test
    void voucherLookupRequiresAMatchingReferenceAndCanOnlyCommitOnce() throws Exception {
        long reward = activeReward("THIRD_PARTY_VOUCHER", 5000, "{\"sku\":\"COFFEE\"}", null);
        var body = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(reward), Map.of("Idempotency-Key", "lookup"), body))
                .isEqualTo(202);
        long id = mapper.readTree(body.toString()).path("redemptionId").asLong();
        String endpoint = "/reconciliation/vouchers/" + id + "/lookup";
        for (String ref : List.of("other", "VP-REF-1", "VP-REF-1")) {
            STUBS.stubFor(get(urlEqualTo("/provision/VP-REF-1")).willReturn(okJson("""
                    {"externalRef":"%s","status":"READY","voucherCode":"synthetic"}
                    """.formatted(ref))));
            assertThat(postJson(endpoint, Map.of(), Map.of(), new StringBuilder())).isEqualTo(200);
            assertThat(sagas.findById(id).orElseThrow().getStatus())
                    .isEqualTo(ref.equals("other") ? SagaStatus.FULFILLING : SagaStatus.COMMITTED);
        }
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/commit")))).hasSize(1);
    }

    @Test
    void asyncVoucherReturns202ThenResumeCommits() throws Exception {
        long rewardId = activeReward("THIRD_PARTY_VOUCHER", 5000, "{\"sku\":\"COFFEE\"}", null);

        StringBuilder body = new StringBuilder();
        int status = postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "k-4"), body);

        assertThat(status).isEqualTo(202);
        JsonNode submitted = mapper.readTree(body.toString());
        assertThat(submitted.path("status").asText()).isEqualTo("FULFILLING");
        long sagaId = submitted.path("redemptionId").asLong();
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/commit")))).isEmpty();

        // Partner webhook arrives (bridge → resume topic). Resume Consumer finishes the Saga.
        String resume = """
                {"eventId":"r-1","eventType":"FulfillmentResume","externalRef":"VP-REF-1",
                 "outcome":"SUCCESS","payload":{"voucherCode":"VCH-COFFEE-9"}}""";
        template.send("loyalty.fulfillment.resume.v1", "VP-REF-1", resume);

        SagaStatus finalStatus = awaitSagaStatus(sagaId);
        assertThat(finalStatus).isEqualTo(SagaStatus.COMMITTED);
        assertThat(sagas.findById(sagaId).orElseThrow().getExternalRef()).isEqualTo("VCH-COFFEE-9");
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/commit")))).hasSize(1);
    }

    @Test
    void idempotentSubmitReplayReturnsOriginalAndReservesOnce() {
        long rewardId = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", null);

        StringBuilder first = new StringBuilder();
        postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "k-dup"), first);
        StringBuilder second = new StringBuilder();
        int status = postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "k-dup"), second);

        assertThat(status).isEqualTo(200);
        assertThat(reserveCalls()).isEqualTo(1);   // second submit short-circuited
        assertThat(mapper(second).path("redemptionId").asLong())
                .isEqualTo(mapper(first).path("redemptionId").asLong());
    }

    @Test
    void rewardCrudAndApprovalGate() throws Exception {
        // Create a DRAFT via REST.
        Map<String, Object> create = Map.of("rewardTypeCode", "CASHBACK", "name", "Test Reward",
                "pointCost", 5000, "fulfillmentParams", Map.of("amount", 50000, "currency", "VND"));
        StringBuilder created = new StringBuilder();
        assertThat(postJson("/programs/1/rewards", create, Map.of(), created)).isEqualTo(201);
        assertThat(created.toString()).contains("\"status\":\"DRAFT\"");
        long rewardId = mapper.readTree(created.toString()).path("rewardId").asLong();

        // ACTIVE without approval ref → 409 MISSING_APPROVAL.
        StringBuilder noApproval = new StringBuilder();
        assertThat(patch("/rewards/" + rewardId, Map.of("status", "ACTIVE"), noApproval)).isEqualTo(409);
        assertThat(noApproval.toString()).contains("MISSING_APPROVAL");

        // ACTIVE with approval ref → 200 ACTIVE.
        StringBuilder approved = new StringBuilder();
        assertThat(patch("/rewards/" + rewardId,
                Map.of("status", "ACTIVE", "bepApprovalRef", "BEP-APV-9"), approved)).isEqualTo(200);
        assertThat(approved.toString()).contains("\"status\":\"ACTIVE\"");
    }

    @Test
    void inventoryExhaustionDropsTheSecondRedemption() {
        long rewardId = activeReward("CASHBACK", 5000, "{\"amount\":50000,\"currency\":\"VND\"}", 1L);

        StringBuilder first = new StringBuilder();
        assertThat(postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "inv-1"), first))
                .isEqualTo(200);
        StringBuilder second = new StringBuilder();
        int status = postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "inv-2"), second);

        assertThat(status).isEqualTo(409);
        assertThat(second.toString()).contains("INVENTORY_EXHAUSTED");
        assertThat(inventories.findById(rewardId).orElseThrow().getRemaining()).isZero();
    }

    @Test
    void tierBoostRedemptionGrantsQualifyingViaCoreAndCommits() {
        long rewardId = activeReward("TIER_BOOST", 5000, "{\"qualifyingDelta\":2000}", null);

        StringBuilder body = new StringBuilder();
        int status = postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", "tb-1"), body);

        assertThat(status).isEqualTo(200);
        assertThat(body.toString()).contains("\"status\":\"COMMITTED\"");
        // The grant must share the transaction that debits the points, including on retry.
        assertThat(STUBS.findAll(postRequestedFor(urlEqualTo("/ledger/earn")))).isEmpty();
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/commit"))
                .withRequestBody(equalToJson("{\"qualifyingDelta\":2000}", true, true)))).hasSize(1);
        assertThat(outboxOf("RedemptionCompleted").getPayload()).contains("tierboost-");
    }

    @Test
    void materialGoodsWithoutProviderReleasesPoints() {
        assertUnconfiguredProvider("MATERIAL_GOODS", "mg-1");
    }

    @Test
    void charityDonationWithoutProviderReleasesPoints() {
        assertUnconfiguredProvider("CHARITY_DONATION", "cd-1");
    }

    private void assertUnconfiguredProvider(String type, String key) {
        long rewardId = activeReward(type, 5000, "{}", null);
        StringBuilder body = new StringBuilder();
        int status = postJson("/redemptions", redemption(rewardId), Map.of("Idempotency-Key", key), body);

        assertThat(status).isEqualTo(200);
        assertThat(body.toString()).contains("\"status\":\"FAILED\"");
        assertThat(reserveCalls()).isEqualTo(1);
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/commit")))).isEmpty();
        assertThat(STUBS.findAll(postRequestedFor(urlPathMatching("/reservations/\\d+/release")))).hasSize(1);
        assertThat(outboxOf("RedemptionFailed").getPayload()).contains("PARTNER_FAILURE");
    }

    private JsonNode mapper(StringBuilder body) {
        try {
            return mapper.readTree(body.toString());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private SagaStatus awaitSagaStatus(long sagaId) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            SagaStatus s = sagas.findById(sagaId).map(x -> x.getStatus()).orElse(null);
            if (s != null && s.isTerminal()) {
                return s;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("saga " + sagaId + " did not reach a terminal status in time");
    }

    @Test
    void concurrentAuditWritersFollowTheLastCommittedEntry(
            @Autowired io.github.batnam.loyalty.redemption.audit.AuditLogWriter audit,
            @Autowired org.springframework.transaction.support.TransactionOperations tx,
            @Autowired org.springframework.jdbc.core.JdbcTemplate db) throws Exception {
        db.execute("create schema audit_race");
        db.execute("create table audit_race.redemption_audit_log (like redemption_audit_log including all)");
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
                from audit_race.redemption_audit_log
                """, Boolean.class)).hasSize(5).containsOnly(true);
    }

    @Test
    void drawingParamsMustFitTheCampaignIdentifiersAndWeight() {
        for (var params : List.of(Map.of(), Map.of("drawingId", "7"), Map.of("drawingId", 0),
                Map.of("drawingId", 1.5), Map.of("drawingId", java.math.BigInteger.ONE.shiftLeft(63)),
                Map.of("drawingId", 7, "weight", -1), Map.of("drawingId", 7, "weight", 1.1),
                Map.of("drawingId", 7, "weight", 2147483648L))) {
            var body = new StringBuilder();
            var draft = Map.of("name", "Entry", "rewardTypeCode", "SWEEPSTAKES",
                    "pointCost", 5000, "fulfillmentParams", params);
            assertThat(postJson("/programs/1/rewards", draft, Map.of(), body)).isEqualTo(400);
            assertThat(body.toString()).contains("BAD_FULFILLMENT_PARAMS");
        }
        assertThat(rewards.count()).isZero();
        long valid = activeReward("SWEEPSTAKES", 5000,
                "{\"drawingId\":9223372036854775807,\"weight\":2147483647}", null);
        assertThat(rewards.findById(valid).orElseThrow().isActive()).isTrue();
        var legacy = rewards.save(Reward.draft(PROGRAM, "SWEEPSTAKES", "Legacy", 5000, "{}"));
        assertThat(patch("/rewards/" + legacy.getRewardId(), Map.of("status", "ACTIVE",
                "bepApprovalRef", "approved"), new StringBuilder())).isEqualTo(400);
    }
}
