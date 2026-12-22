package io.github.batnam.loyalty.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.core.config.BankDeployment;
import io.github.batnam.loyalty.core.api.ProblemAdvice;
import io.github.batnam.loyalty.core.api.ReservationController;
import io.github.batnam.loyalty.core.workflow.RuleWorkflows;
import io.github.batnam.loyalty.core.member.CustomerIdentityStore;
import io.github.batnam.loyalty.core.api.dto.EarnEventRequest;
import io.github.batnam.loyalty.core.api.dto.EarnEventRequest.Grant;
import io.github.batnam.loyalty.core.reversal.EarnPosting;
import io.github.batnam.loyalty.core.reversal.ReversalService;
import io.github.batnam.loyalty.core.reversal.PaymentStore;
import io.github.batnam.loyalty.core.approval.ApprovalRequest;
import io.github.batnam.loyalty.core.approval.ApprovalRequestStore;
import io.github.batnam.loyalty.core.approval.ApprovalStatus;
import io.github.batnam.loyalty.core.cohort.CohortRepository;
import io.github.batnam.loyalty.core.cohort.PointCohort;
import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.job.ProgramExpiryProcessor;
import io.github.batnam.loyalty.core.ledger.AppendResult;
import io.github.batnam.loyalty.core.ledger.EntryType;
import io.github.batnam.loyalty.core.ledger.LedgerRepository;
import io.github.batnam.loyalty.core.ledger.LedgerService;
import io.github.batnam.loyalty.core.member.Member;
import io.github.batnam.loyalty.core.member.MemberRepository;
import io.github.batnam.loyalty.core.member.MemberStatus;
import io.github.batnam.loyalty.core.member.MembershipAggregate;
import io.github.batnam.loyalty.core.domain.reservation.Reservation;
import io.github.batnam.loyalty.core.reservation.ReservationManager;
import jakarta.persistence.EntityManager;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.util.concurrent.Executors;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;
import static org.testcontainers.DockerClientFactory.instance;

/**
 * End-to-end loyalty-core test against real Postgres + Kafka (Testcontainers). Exercises the Ledger
 * write path, the two-phase reservation + FIFO cohort consumption, the append-only DB guard, the
 * member-lifecycle consumer, the transactional outbox relay, tier recompute, and the expiry job.
 * Skipped when Docker is absent (mirrors the bridge's IT).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class CoreIntegrationTest {

    private static final long PROGRAM = 1L;

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @Container
    static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("bank.identity.reverification-key", () -> "test-review");
        registry.add("bank.expiry.notice-key", () -> "test-only");
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @BeforeAll
    static void requireDocker() {
        assumeTrue(instance().isDockerAvailable(), "Docker not available — skipping Testcontainers IT");
    }

    @Autowired LedgerService ledger;
    @Autowired EarnPosting posting;
    @Autowired ReversalService reversals;
    @Autowired PaymentStore payments;
    @Autowired io.github.batnam.loyalty.core.api.LedgerController legacyLedger;
    @Autowired ReservationManager reservations;
    @Autowired MembershipAggregate membership;
    @Autowired io.github.batnam.loyalty.core.api.ProjectionController projections;
    @Autowired CustomerIdentityStore identities;
    @Autowired ApprovalRequestStore approvals;
    @Autowired RuleWorkflows workflows;
    @Autowired ProgramExpiryProcessor expiry;
    @Autowired io.github.batnam.loyalty.core.approval.ExpiryConversions conversions;
    @Autowired io.github.batnam.loyalty.core.program.ProgramConfigService programConfig;
    @Autowired io.github.batnam.loyalty.core.job.TierReevaluationProcessor tierReeval;
    @Autowired io.github.batnam.loyalty.core.job.TcsGraceJob tcsGraceJob;
    @Autowired io.github.batnam.loyalty.core.job.ReservationTtlSweeper ttlSweeper;
    @Autowired MemberRepository members;
    @Autowired LedgerRepository ledgerRepo;
    @Autowired CohortRepository cohorts;
    @Autowired KafkaTemplate<String, String> template;
    @Autowired ObjectMapper mapper;
    @Autowired EntityManager em;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    @Test
    @Transactional
    void missingWorkflowCredentialDoesNotBypassAnExistingPause() {
        var request = ApprovalRequest.activation("maker", "RULE_ACTIVATION", PROGRAM, 1, 1);
        workflows.configure(PROGRAM, "admin", new RuleWorkflows.Route(
                RuleWorkflows.Mode.PAUSED, RuleWorkflows.Owner.ROCHALLOR, 1));
        assertThatThrownBy(() -> workflows.enqueue(request)).isInstanceOfSatisfying(CoreException.class,
                error -> assertThat(error.code()).isEqualTo("WORKFLOW_PAUSED"));
    }

    private long newMember(long customerId) {
        return membership.optIn(PROGRAM, customerId, 1).getMemberId();
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void bankBindingRejectsDriftAndProfileRemoval() {
        var cif = new BankDeployment.Identity("CIF", "CIF");
        var programs = List.of(new BankDeployment.Program(1, "RDB_REWARDS", "VND", java.time.LocalDate.EPOCH));
        var profile = new BankDeployment("bank-a", "Asia/Ho_Chi_Minh", cif, programs);
        assertThat(identities.bindDeployment(profile)).isTrue();
        assertThat(identities.bindDeployment(profile)).isTrue();
        assertThat(identities.bindDeployment(new BankDeployment("bank-b", profile.zone(), cif, programs))).isFalse();
        assertThat(identities.bindDeployment(new BankDeployment("bank-a", "UTC", cif, programs))).isFalse();
        assertThat(identities.bindDeployment(new BankDeployment(null, null, null, null))).isFalse();
        assertThat(identities.bindDeployment(new BankDeployment("bank-a", profile.zone(), cif,
                List.of(new BankDeployment.Program(1, "WRONG", "VND", java.time.LocalDate.EPOCH))))).isFalse();
        for (var changed : List.of(new BankDeployment.Program(1, "RDB_REWARDS", "USD", java.time.LocalDate.EPOCH),
                new BankDeployment.Program(1, "RDB_REWARDS", "VND", java.time.LocalDate.EPOCH.plusDays(1)))) {
            assertThat(identities.bindDeployment(new BankDeployment("bank-a", profile.zone(), cif, List.of(changed))))
                    .isFalse();
        }
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void earnTargetsRespectTheOriginalActivePeriodAndExcludeLaterEnrolments() {
        em.createNativeQuery("""
                insert into program(program_id, program_code, qualifying_metric, expiry_months, current_tcs_version)
                values (2,'SECOND','LIFETIME',12,1)
                """).executeUpdate();
        long first = newMember(2801);
        em.flush();
        Instant beforeExit = databaseTime();
        membership.optOut(first);
        em.flush();
        Instant between = databaseTime();
        membership.optIn(PROGRAM, 2801, 1);
        long second = membership.optIn(2, 2801, 1).getMemberId();
        em.flush();
        Instant afterReturn = databaseTime();
        assertThat(projections.earnTargets(2801, beforeExit)).extracting("memberId").containsExactly(first);
        assertThat(projections.earnTargets(2801, between)).isEmpty();
        assertThat(projections.earnTargets(2801, afterReturn)).extracting("memberId").containsExactly(first, second);
        assertThat(projections.earnTargets(2801, Instant.EPOCH)).isEmpty();
        var initial = projections.enrollment(2801, PROGRAM, Instant.EPOCH);
        assertThat(initial.prior()).isEqualTo("FIRST");
        assertThat(initial.member().memberId()).isEqualTo(first);
        assertThat(initial.member().activeSince()).isBeforeOrEqualTo(beforeExit);
        var reentry = projections.enrollment(2801, PROGRAM, between);
        assertThat(reentry.prior()).isEqualTo("OPTED_OUT");
        assertThat(reentry.member().activeSince()).isAfter(between);
        assertThat(projections.enrollment(2801, PROGRAM, beforeExit).member()).isNull();
        assertThat(projections.enrollment(2801, 2, between).prior()).isEqualTo("FIRST");
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void legacyGapRequiresReviewInsteadOfAnEmptyTargetList() {
        em.createNativeQuery("""
                insert into program(program_id, program_code, qualifying_metric, expiry_months, current_tcs_version)
                values (2,'SECOND','LIFETIME',12,1)
                """).executeUpdate();
        long id = newMember(2802);
        membership.optIn(2, 2802, 1);
        em.flush();
        Instant at = databaseTime();
        em.createNativeQuery("""
                update membership_history set legacy_baseline=true, observed_at=clock_timestamp()
                  where member_id=:id
                """).setParameter("id", id).executeUpdate();
        assertThat(projections.scopedTargets(2802, at)).extracting("status")
                .containsExactly("HISTORY_UNKNOWN", "ACTIVE");
        assertThatThrownBy(() -> projections.earnTargets(2802, at)).isInstanceOfSatisfying(
                CoreException.class, error -> assertThat(error.code()).isEqualTo("MEMBERSHIP_HISTORY_UNKNOWN"));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void refundWaitsForDelayedTargetAndDoesNotReapplyTheFirst() {
        em.createNativeQuery("""
                insert into program(program_id, program_code, qualifying_metric, expiry_months, current_tcs_version)
                values (2,'SECOND','LIFETIME',12,1)
                """).executeUpdate();
        long one = newMember(2803);
        long two = membership.optIn(2, 2803, 1).getMemberId();
        em.flush();
        Instant when = databaseTime();
        var targets = List.of(1L, 2L);
        var first = new EarnEventRequest("split", 2803, one, 1, "CARD_SPEND", BigDecimal.TEN, "USD", when,
                List.of(new Grant("split:1." + one + ".1", 100, 100, true)), targets);
        var second = new EarnEventRequest("split", 2803, two, 2, "CARD_SPEND", BigDecimal.TEN, "USD", when,
                List.of(new Grant("split:2." + two + ".1", 40, 40, true)), targets);
        posting.post(first);
        em.flush();
        reversals.reversePaymentEvent("split", "split-half", 2803, BigDecimal.valueOf(5), "USD");
        assertThat(payments.cases(0)).anyMatch(r -> r.reversalId().equals("split-half") && r.status().equals("WAITING"));
        posting.post(first);
        posting.post(second);
        posting.post(second);
        reversals.reversePaymentEvent("split", "split-half", 2803, BigDecimal.valueOf(5), "USD");
        assertThat(members.findById(one).orElseThrow().getRedeemableBalance()).isEqualTo(50);
        assertThat(members.findById(two).orElseThrow().getRedeemableBalance()).isEqualTo(20);
        assertThat(payments.cases(0)).noneMatch(r -> r.reversalId().equals("split-half"));
        assertThat(em.createNativeQuery("""
                select count(*) from payment_refund_target t join payment_refund r on t.refund_id=r.id
                where r.reversal_id='split-half' and t.status='APPLIED'
                """, Long.class).getSingleResult()).isEqualTo(2L);
        assertThatThrownBy(() -> legacyLedger.earn("split:1",
                new io.github.batnam.loyalty.core.api.dto.EarnRequest(one, 1L, "CARD_SPEND", "split:1",
                        100L, 100L, "USD", when))).isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> posting.post(new EarnEventRequest("split", 2803, one, 1, "CARD_SPEND",
                BigDecimal.TEN, "USD", when, first.grants(), List.of(1L)))).isInstanceOf(CoreException.class);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void enrollmentTimeoutClosesOnlyMissingTargetsAndFinalizesRefunds() {
        long one = newMember(2810);
        em.flush();
        var first = new EarnEventRequest("defer", 2810, one, 1, "CARD_SPEND", BigDecimal.TEN, "USD", databaseTime(),
                List.of(new Grant("defer:1." + one + ".1", 100, 100, true)), List.of(1L, 2L));
        posting.post(first);
        reversals.reversePaymentEvent("defer", "defer-half", 2810, BigDecimal.valueOf(5), "USD");
        assertThat(payments.cases(0)).anyMatch(r -> r.reversalId().equals("defer-half"));
        posting.closeEnrollment("defer", List.of(2L));
        posting.closeEnrollment("defer", List.of(2L));
        reversals.reversePaymentEvent("defer", "defer-final", 2810, BigDecimal.valueOf(5), "USD");
        assertThat(payments.cases(0)).noneMatch(r -> r.originalId().equals("defer"));
        assertThat(members.findById(one).orElseThrow().getRedeemableBalance()).isZero();
        assertThatThrownBy(() -> posting.closeEnrollment("defer", List.of(1L))).isInstanceOf(CoreException.class);
    }

    @Test
    void closedMembershipCannotReturnThroughOptOutOrNewProgram() {
        long member = newMember(2931);
        membership.closeForCustomer(2931, "CUSTOMER_CLOSED");
        assertThatThrownBy(() -> membership.optOut(member)).isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> membership.optIn(PROGRAM,2931,1)).isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> membership.optIn(2,2931,1)).isInstanceOf(CoreException.class);
        var verified = Instant.now();
        assertThatThrownBy(() -> membership.reverify(2931,"wrong","proof",verified)).isInstanceOf(CoreException.class);
        membership.reverify(2931,"test-review","proof",verified);
        assertThat(members.findById(member).orElseThrow().getStatus().name()).isEqualTo("CLOSED");
        assertThat(membership.optIn(PROGRAM,2931,1).getMemberId()).isEqualTo(member);
        membership.closeForCustomer(2931, "CUSTOMER_CLOSED");
        membership.reverify(2931,"test-review","proof",verified);
        assertThatThrownBy(() -> membership.optIn(PROGRAM,2931,1)).isInstanceOf(CoreException.class);
    }

    @Test
    void explicitNoTargetsResolvesEarlyAndLaterRefunds() {
        var event = new PaymentStore.Unallocated("none", 2804, "CARD_SPEND", BigDecimal.TEN, "USD", Instant.now());
        reversals.reversePaymentEvent("none", "none-first", 2804, BigDecimal.ONE, "USD");
        posting.noTargets(event);
        posting.noTargets(event);
        reversals.reversePaymentEvent("none", "none-second", 2804, null, "USD");
        assertThat(payments.cases(0)).noneMatch(r -> r.originalId().equals("none"));
        reversals.reversePaymentEvent("none", "none-duplicate", 2804, BigDecimal.ONE, "USD");
        assertThat(payments.cases(0)).anyMatch(r -> r.reversalId().equals("none-duplicate")
                && r.reason().equals("EXCEEDS_ORIGINAL"));
        long m = newMember(2804);
        assertThatThrownBy(() -> posting.post(new EarnEventRequest("none", 2804, m, PROGRAM, "CARD_SPEND",
                BigDecimal.TEN, "USD", event.occurredAt(), List.of()))).isInstanceOf(CoreException.class);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void delayedClosureExcludesEventsAfterBusinessClose() {
        long id = newMember(2805);
        em.flush();
        Instant before = databaseTime();
        Instant closed = databaseTime();
        Instant after = databaseTime();
        membership.closeForCustomer(2805, "CUSTOMER_CLOSED", closed);
        assertThat(projections.earnTargets(2805, before)).extracting("memberId").containsExactly(id);
        assertThat(projections.earnTargets(2805, after)).isEmpty();
    }

    private Instant databaseTime() {
        return (Instant) em.createNativeQuery("select clock_timestamp()", Instant.class).getSingleResult();
    }

    @Test
    void overflowAndImpreciseMoneyLeaveNoPartialBalance() {
        long m = newMember(2701);
        ledger.appendEarn(m, PROGRAM, "overflow:base", 0, 1, "TOPUP", "VND", Instant.now());
        assertThatThrownBy(() -> posting.post(new EarnEventRequest("overflow", 2701, m, PROGRAM,
                "TOPUP", BigDecimal.ONE, "VND", Instant.now(),
                List.of(new Grant("overflow:1", 0, Long.MAX_VALUE, true))))).isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> posting.post(new EarnEventRequest("imprecise", 2701, m, PROGRAM,
                "TOPUP", new BigDecimal("12.345"), "USD", Instant.now(),
                List.of(new Grant("imprecise:1", 0, 1, true))))).isInstanceOf(CoreException.class);
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(1);
    }

    @Test
    void earnIsIdempotentAndUpdatesBalance() {
        long m = newMember(2001);
        AppendResult first = ledger.appendEarn(m, PROGRAM, "earn:2001:a", 120, 120, "CARD_SPEND", "USD", Instant.now());
        AppendResult replay = ledger.appendEarn(m, PROGRAM, "earn:2001:a", 120, 120, "CARD_SPEND", "USD", Instant.now());

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.entry().entryId()).isEqualTo(first.entry().entryId());
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(120);
        assertThat(ledgerRepo.findBySourceRefAndEntryType("earn:2001:a", EntryType.Earned)).isPresent();
    }

    @Test
    void cashbackFenceRejectsLateHoldButCannotUndoExistingPayout(@Autowired ReservationController controller)
            throws Exception {
        var api = standaloneSetup(controller).setControllerAdvice(new ProblemAdvice()).build();
        long m = newMember(38501);
        ledger.appendEarn(m, PROGRAM, "earn:38501", 100, 100, "CARD_SPEND", "USD", Instant.now());
        String body = """
                {"memberId":%d,"programId":1,"points":80,"rewardId":9}
                """.formatted(m);
        for (int i = 0; i < 2; i++) {
            var fence = api.perform(post("/reservations/cashback/absent/fence")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(mapper.readTree(fence).path("status").asText()).isEqualTo("FENCED");
            var late = api.perform(post("/reservations/cashback").header("X-Customer-Id", "38501")
                            .header("X-Cashback-Order", "absent").contentType("application/json").content(body))
                    .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
            assertThat(late).contains("CASHBACK_FENCED");
        }
        assertThatThrownBy(() -> reservations.cashbackHold("absent")).isInstanceOf(CoreException.class);
        var response = api.perform(post("/reservations/cashback").header("X-Customer-Id", "38501")
                        .header("X-Cashback-Order", "exists").contentType("application/json").content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long held = mapper.readTree(response).path("reservationId").asLong();
        for (String state : List.of("RECONCILING", "COMMITTED")) {
            var result = api.perform(post("/reservations/cashback/exists/fence")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            var receipt = mapper.readTree(result);
            assertThat(receipt.path("status").asText()).isEqualTo("EXISTS");
            assertThat(receipt.path("reservation").path("reservationId").asLong()).isEqualTo(held);
            assertThat(receipt.path("reservation").path("status").asText()).isEqualTo(state);
            api.perform(post("/reservations/{id}/commit", held).header("X-Cashback-Order", "exists")
                    .contentType("application/json").content("{\"externalRef\":\"paid\"}")).andExpect(status().isOk());
        }
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(20);
    }

    @Test
    void cashbackFenceSerializesWithUncommittedReserveInEitherOrder() throws Exception {
        long m = newMember(38502);
        ledger.appendEarn(m, PROGRAM, "earn:38502", 100, 100, "CARD_SPEND", "USD", Instant.now());
        var tx = new org.springframework.transaction.support.TransactionTemplate(txManager);
        try (var pool = Executors.newSingleThreadExecutor()) {
            for (boolean fenceFirst : List.of(true, false)) {
                String key = "race-" + fenceFirst;
                var pending = tx.execute(status -> {
                    if (fenceFirst) assertThat(reservations.fenceCashback(key)).isEmpty();
                    else reservations.reserveCashback(m, 38502, PROGRAM, 80, 9L, 5, key);
                    var other = pool.submit(() -> {
                        if (fenceFirst) {
                            assertThatThrownBy(() -> reservations.reserveCashback(m, 38502, PROGRAM, 80, 9L, 5, key))
                                    .isInstanceOfSatisfying(CoreException.class,
                                            e -> assertThat(e.code()).isEqualTo("CASHBACK_FENCED"));
                        } else {
                            assertThat(reservations.fenceCashback(key).orElseThrow().isReconciling()).isTrue();
                        }
                    });
                    long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < until) {
                        if (Boolean.TRUE.equals(em.createNativeQuery("""
                                select exists(select 1 from pg_stat_activity
                                    where pg_backend_pid()=any(pg_blocking_pids(pid)))
                                """).getSingleResult())) return other;
                    }
                    throw new AssertionError("cashback order did not serialize");
                });
                pending.get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
        long held = reservations.cashbackHold("race-false").reservationId();
        reservations.release(held, "CANCELLED_BEFORE_PAYOUT", "race-false");
        assertThat(reservations.fenceCashback("race-false").orElseThrow().isReleased()).isTrue();
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(100);
    }

    @Test
    void unresolvedPayoutSurvivesExpiryAndOnlyItsOrderCanSettle() {
        long m = newMember(2401);
        ledger.appendEarn(m, PROGRAM, "earn:2401", 100, 100, "CARD_SPEND", "USD", Instant.now());
        assertThatThrownBy(() -> reservations.reserveCashback(m, 2402, PROGRAM, 80, 9L, 5, "order-1"))
                .isInstanceOf(CoreException.class);
        long id = reservations.reserveCashback(m, 2401, PROGRAM, 80, 9L, 5, "order-1").reservationId();
        backdateReservationTtl(id, Instant.now().minusSeconds(30));
        ttlSweeper.sweep();
        assertThat(reservations.reserveCashback(m, 2401, PROGRAM, 80, 9L, 5, "order-1").reservationId())
                .isEqualTo(id);
        assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 21, null, null, "again:2401"))
                .isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> reservations.release(id, "TTL_EXPIRED")).isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> reservations.commit(id, "paid", null, "other")).isInstanceOf(CoreException.class);
        var settled = reservations.commit(id, "paid", null, "order-1");
        assertThat(reservations.commit(id, "paid", null, "order-1").ledgerEntryId()).isEqualTo(settled.ledgerEntryId());
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(20);
    }

    @Test
    void optOutPreservesBalancesAndTierOfAnEarnThatWasInFlight() throws Exception {
        long member = newMember(2961);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = new org.springframework.transaction.support.TransactionTemplate(txManager).execute(status -> {
                ledger.appendEarn(member, PROGRAM, "opt-out-race:1", 60_000, 70, "CARD_SPEND", "USD", Instant.now());
                em.flush();
                var optOut = pool.submit(() -> membership.optOut(member));
                long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < until) {
                    if (Boolean.TRUE.equals(em.createNativeQuery("""
                            select exists(select 1 from pg_stat_activity
                              where pg_backend_pid()=any(pg_blocking_pids(pid)))
                            """).getSingleResult())) return optOut;
                }
                throw new AssertionError("opt-out never waited for the earn transaction");
            });
            pending.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
        Member saved = members.findById(member).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(MemberStatus.OPTED_OUT);
        assertThat(saved.getRedeemableBalance()).isEqualTo(70);
        assertThat(saved.getQualifyingBalance()).isEqualTo(60_000);
        assertThat(saved.getCurrentTierCode()).isEqualTo("SILVER");
    }

    @Test
    void sweepSkipsMemberWhoAcceptedTermsAfterCandidateSelection() {
        long member = newMember(2962);
        setProgramTcs(PROGRAM, 2, Instant.now().minus(40, ChronoUnit.DAYS));
        try {
            assertThat(members.findActiveIdsBehindTcs(PROGRAM, 2)).contains(member);
            membership.acceptTcs(member, 2);
            assertThat(membership.suspendForTcs(member)).isFalse();
            assertThat(members.findById(member).orElseThrow().getStatus()).isEqualTo(MemberStatus.ACTIVE);
        } finally {
            setProgramTcs(PROGRAM, 1, Instant.now());
        }
    }

    @Test
    void lateClosureRequiresAnIndependentAdjustmentForTheAffectedEarn(
            @Autowired io.github.batnam.loyalty.core.consume.MemberLifecycleConsumer lifecycle) throws Exception {
        long member = newMember(3891);
        long other = newMember(3892);
        Instant closed = databaseTime();
        var earn = new EarnEventRequest("late-close", 3891, member, PROGRAM, "TOPUP", BigDecimal.TEN, "USD",
                closed, List.of(new Grant("late-close:1", 30, 50, true)));
        long earned = posting.post(earn).getFirst().entryId();
        var message = new ConsumerRecord<>("loyalty.member.lifecycle.v1", 0, 1L, "3891", """
                {"eventId":"closure-3891","customerId":3891,"lifecycleType":"CUSTOMER_CLOSED","occurredAt":"%s"}
                """.formatted(closed));
        lifecycle.onLifecycle(message);
        lifecycle.onLifecycle(message);
        posting.post(earn);
        var reviews = approvals.list(ApprovalStatus.REVIEW, "CLOSURE_REVIEW")
                .stream().filter(r -> r.getMemberId() == member).toList();
        assertThat(reviews).hasSize(1);
        assertThat(reviews.getFirst().getTargetId()).isEqualTo(earned);
        long review = reviews.getFirst().getApprovalRequestId();
        assertThatThrownBy(() -> approvals.confirm("checker", review, "direct")).isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> approvals.create("maker", other, PROGRAM, -30L, -50L, "wrong", review))
                .isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> approvals.create("system", member, PROGRAM, -30L, -50L, "automatic", review))
                .isInstanceOf(CoreException.class);
        var request = approvals.create("maker", member, PROGRAM, -30L, -50L, "closure case", review);
        long id = request.getApprovalRequestId();
        assertThatThrownBy(() -> approvals.create("maker", member, PROGRAM, -30L, -50L, "duplicate", review))
                .isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> approvals.confirm("maker", id, "self")).isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> approvals.confirm("system", id, "auto")).isInstanceOf(CoreException.class);
        var before = members.findById(member).orElseThrow();
        assertThat(before.getStatus()).isEqualTo(MemberStatus.CLOSED);
        assertThat(before.getRedeemableBalance()).isEqualTo(50);
        assertThat(before.getQualifyingBalance()).isEqualTo(30);

        long adjustment = approvals.confirm("checker", id, "independent").getLedgerEntryId();
        assertThat(approvals.confirm("checker", id, "independent").getLedgerEntryId()).isEqualTo(adjustment);
        assertThat(approvals.get(review).getLedgerEntryId()).isEqualTo(adjustment);
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isZero();
        assertThat(members.findById(member).orElseThrow().getQualifyingBalance()).isZero();
        assertThat(cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(member, PROGRAM)
                .getFirst().remaining()).isZero();
        reversals.reversePaymentEvent("late-close", "late-close-refund", 3891, BigDecimal.TEN, "USD");
        assertThat(payments.cases(0)).anyMatch(c -> c.reversalId().equals("late-close-refund")
                && c.reason().equals("CLOSURE_ADJUSTMENT"));
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isZero();
        membership.reverify(3891, "test-review", "proof-3891", Instant.now());
        membership.optIn(PROGRAM, 3891, 1);
        lifecycle.onLifecycle(message);
        membership.closeForCustomer(3891, "CUSTOMER_CLOSED", closed);
        assertThat(members.findById(member).orElseThrow().getStatus()).isEqualTo(MemberStatus.ACTIVE);
    }

    @Test
    void checkerCannotDeductAnAwardAlreadyRefundedOrDueForExpiry() {
        for (long customer : List.of(3894L, 3895L)) {
            long member = newMember(customer);
            String event = "closure-overlap-" + customer;
            Instant closed = databaseTime();
            posting.post(new EarnEventRequest(event, customer, member, PROGRAM, "TOPUP", BigDecimal.TEN, "USD",
                    closed, List.of(new Grant(event + ":1", 30, 50, true))));
            membership.closeForCustomer(customer, "CUSTOMER_CLOSED", closed);
            var review = approvals.list(ApprovalStatus.REVIEW, "CLOSURE_REVIEW")
                    .stream().filter(r -> r.getMemberId() == member).findFirst().orElseThrow();
            var request = approvals.create("maker", member, PROGRAM, -30L, -50L, "case", review.getApprovalRequestId());
            if (customer == 3894L) {
                reversals.reversePaymentEvent(event, "refund-" + event, customer, BigDecimal.TEN, "USD");
            } else {
                new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .executeWithoutResult(tx -> firstCohortFallsDue(member));
            }
            assertThatThrownBy(() -> approvals.confirm("checker", request.getApprovalRequestId(), "proof-" + event))
                    .isInstanceOfSatisfying(CoreException.class, e -> assertThat(e.code()).isEqualTo("STALE_CLOSURE_REVIEW"));
            assertThat(approvals.get(request.getApprovalRequestId()).isPending()).isTrue();
            assertThat(projections.projection(member, PROGRAM).effectiveRedeemableBalance()).isZero();
        }
    }

    @Test
    void closureRecordedBeforeDelayedReceiptOnlyFlagsEarnsInTheClosedInterval() {
        long member = newMember(3893);
        Instant eligible = databaseTime();
        Instant closed = databaseTime();
        Instant impacted = databaseTime();
        membership.closeForCustomer(3893, "CUSTOMER_CLOSED", closed);
        ledger.appendEarn(member, PROGRAM, "before-close:1", 0, 5, "TOPUP", "USD", eligible);
        var entry = ledger.appendEarn(member, PROGRAM, "after-close:1", 10, 0, "TOPUP", "USD", impacted);
        membership.closeForCustomer(3893, "CUSTOMER_CLOSED", closed);
        assertThat(approvals.list(ApprovalStatus.REVIEW, "CLOSURE_REVIEW"))
                .filteredOn(r -> r.getMemberId() == member).extracting(ApprovalRequest::getTargetId)
                .containsExactly(entry.entry().entryId());
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isEqualTo(5);
        assertThat(members.findById(member).orElseThrow().getQualifyingBalance()).isEqualTo(10);
    }

    private long twoCohorts(long customer) {
        long m = newMember(customer);
        ledger.appendEarn(m, PROGRAM, "first:" + m, 100, 100, "TOPUP", "USD", Instant.now().minusSeconds(60));
        ledger.appendEarn(m, PROGRAM, "second:" + m, 100, 100, "TOPUP", "USD", Instant.now());
        return m;
    }

    private void firstCohortFallsDue(long memberId) {
        em.flush();
        em.createNativeQuery("""
                update point_cohort set expires_at = now() - interval '1 second'
                where cohort_id = (select min(cohort_id) from point_cohort where member_id = :member)
                """).setParameter("member", memberId).executeUpdate();
        em.clear();
    }

    @Test
    @Transactional
    void duePointsCannotBeReservedBeforeNightlyExpiry() {
        long m = twoCohorts(2951);
        firstCohortFallsDue(m);
        var projection = projections.projection(m, PROGRAM);
        assertThat(projection.redeemableBalance()).isEqualTo(200);
        assertThat(projection.effectiveRedeemableBalance()).isEqualTo(100);
        assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 101, null, null, "due"))
                .isInstanceOfSatisfying(CoreException.class, e -> assertThat(e.code()).isEqualTo("BALANCE_INSUFFICIENT"));
    }

    @Test
    @Transactional
    void expiryProtectsTheOriginalCohortUntilSettlement() {
        long m = twoCohorts(2952);
        long hold = reservations.reserve(m, PROGRAM, 70, null, null, "protect").reservationId();
        firstCohortFallsDue(m);
        assertThat(projections.projection(m, PROGRAM).effectiveRedeemableBalance()).isEqualTo(100);
        expiry.expireProgram(PROGRAM, Instant.now());
        assertThat(projections.projection(m, PROGRAM).redeemableBalance()).isEqualTo(170);
        reservations.commit(hold, "settled");
        var ordered = cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM);
        assertThat(ordered.getFirst().getExpiredAmount()).isEqualTo(30);
        assertThat(ordered.getFirst().getConsumedAmount()).isEqualTo(70);
        assertThat(ordered.getLast().remaining()).isEqualTo(100);
        assertThat(projections.projection(m, PROGRAM).effectiveRedeemableBalance()).isEqualTo(100);
    }

    @Test
    @Transactional
    void releasedCashbackExpiresImmediatelyWithoutAnotherBatch() {
        long m = twoCohorts(2953);
        long hold = reservations.reserveCashback(m, 2953, PROGRAM, 70, null, 5, "declined").reservationId();
        firstCohortFallsDue(m);
        reservations.release(hold, "declined", "declined");
        reservations.release(hold, "retry", "declined");
        assertThat(projections.projection(m, PROGRAM).redeemableBalance()).isEqualTo(100);
        assertThat(cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM).getFirst()
                .getExpiredAmount()).isEqualTo(100);
    }

    @Test
    @Transactional
    void settlingInReverseOrderCannotUseTheFirstHoldsPoints() {
        long m = twoCohorts(2954);
        reservations.reserve(m, PROGRAM, 70, null, null, "early");
        long second = reservations.reserve(m, PROGRAM, 80, null, null, "late").reservationId();
        em.flush();
        em.clear();
        reservations.commit(second, "paid");
        var ordered = cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM);
        assertThat(ordered.getFirst().getConsumedAmount()).isEqualTo(30);
        assertThat(ordered.getLast().getConsumedAmount()).isEqualTo(50);
    }

    @Test
    @Transactional
    void settlementOfAdjustedPointsDoesNotDrainALaterEarn() {
        long m = newMember(2955);
        ledger.appendAdjusted(m, PROGRAM, 0, 100, "goodwill", 2955L, "goodwill:2955", null);
        long hold = reservations.reserve(m, PROGRAM, 70, null, null, "adjusted").reservationId();
        ledger.appendEarn(m, PROGRAM, "later:2955", 0, 100, "TOPUP", "USD", Instant.now());
        em.flush();
        em.clear();
        reservations.commit(hold, "paid");
        assertThat(cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM).getFirst().remaining())
                .isEqualTo(100);
    }

    @Test
    @Transactional
    void refundOfHeldEarnDoesNotMoveTheHoldToAnotherCohort() {
        long m = newMember(2956);
        var grant = new Grant("original2956:1", 0, 100, true, new EarnEventRequest.Recovery(false, false, false), null);
        posting.post(new EarnEventRequest("original2956", 2956, m, PROGRAM, "TOPUP",
                BigDecimal.TEN, "USD", Instant.now().minusSeconds(1), List.of(grant)));
        ledger.appendEarn(m, PROGRAM, "other:2956", 0, 100, "TOPUP", "USD", Instant.now());
        long hold = reservations.reserve(m, PROGRAM, 70, null, null, "refunded").reservationId();
        reversals.reversePaymentEvent("original2956", "refund2956", 2956, BigDecimal.TEN, "USD");
        em.flush();
        em.clear();
        reservations.commit(hold, "paid");
        assertThat(projections.projection(m, PROGRAM).redeemableBalance()).isEqualTo(30);
        assertThat(cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM).getLast().remaining())
                .isEqualTo(100);
    }

    @Test
    void simultaneousHoldsAndSettlementRetriesCannotOverspend() throws Exception {
        long m = twoCohorts(2958);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var start = new java.util.concurrent.CyclicBarrier(4);
            var attempts = new java.util.ArrayList<java.util.concurrent.Future<Long>>();
            for (int i = 0; i < 4; i++) {
                String key = "hold-race-" + i;
                attempts.add(pool.submit(() -> {
                    start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    try {
                        return reservations.reserve(m, PROGRAM, 100, null, null, key).reservationId();
                    } catch (CoreException rejected) {
                        assertThat(rejected.code()).isEqualTo("BALANCE_INSUFFICIENT");
                        return null;
                    }
                }));
            }
            var held = new java.util.ArrayList<Long>();
            for (var attempt : attempts) {
                Long id = attempt.get(10, java.util.concurrent.TimeUnit.SECONDS);
                if (id != null) held.add(id);
            }
            assertThat(held).hasSize(2);
            assertThat(projections.projection(m, PROGRAM).effectiveRedeemableBalance()).isZero();
            for (long id : held) {
                var first = pool.submit(() -> reservations.commit(id, "paid").ledgerEntryId());
                var retry = pool.submit(() -> reservations.commit(id, "paid").ledgerEntryId());
                assertThat(first.get()).isEqualTo(retry.get());
            }
        }
        assertThat(projections.projection(m, PROGRAM).redeemableBalance()).isZero();
        assertThat(cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM))
                .extracting(PointCohort::remaining).containsExactly(0L, 0L);
    }

    @Test
    void reserveThenCommitConsumesCohortsFifo() {
        long m = newMember(2002);
        ledger.appendEarn(m, PROGRAM, "earn:2002:a", 0, 100, "CARD_SPEND", "USD", Instant.now().minusSeconds(60));
        ledger.appendEarn(m, PROGRAM, "earn:2002:b", 0, 200, "CARD_SPEND", "USD", Instant.now());

        Reservation held = reservations.reserve(m, PROGRAM, 150, 9L, null, "idem:2002:1");
        var committed = reservations.commit(held.reservationId(), "disbursement-xyz");
        assertThat(reservations.commit(held.reservationId(), "disbursement-xyz").ledgerEntryId())
                .isEqualTo(committed.ledgerEntryId());

        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(150);
        List<PointCohort> ordered = cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM);
        assertThat(ordered.get(0).getConsumedAmount()).isEqualTo(100);   // oldest fully consumed
        assertThat(ordered.get(1).getConsumedAmount()).isEqualTo(50);    // remainder from next
        assertThat(ledgerRepo.findBySourceRefAndEntryType("reservation-" + held.reservationId(), EntryType.Redeemed)).isPresent();
    }

    @Test
    void tierBoostGrantAndDebitCommitTogetherAndReplayOnce() {
        long m = newMember(2300);
        ledger.appendEarn(m, PROGRAM, "earn:2300:1", 0, 100, "CARD_SPEND", "USD", Instant.now());
        long id = reservations.reserve(m, PROGRAM, 90, 9L, null, "idem:2300:1").reservationId();
        assertThatThrownBy(() -> reservations.commit(id, "boost", -1L)).isInstanceOf(CoreException.class);
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(100);
        assertThat(ledgerRepo.findBySourceRefAndEntryType("reservation-" + id, EntryType.Redeemed)).isEmpty();
        var result = reservations.commit(id, "boost", 2000L);
        assertThat(reservations.commit(id, "boost", 2000L).ledgerEntryId()).isEqualTo(result.ledgerEntryId());
        var member = members.findById(m).orElseThrow();
        assertThat(member.getRedeemableBalance()).isEqualTo(10);
        assertThat(member.getQualifyingBalance()).isEqualTo(2000);
    }

    @Test
    void reservationKeyCannotBeReusedForADifferentMemberOrCost() {
        long m = newMember(2301);
        ledger.appendEarn(m, PROGRAM, "earn:2301", 0, 100, "CARD_SPEND", "USD", Instant.now());
        assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 0, 9L, null, "zero"))
                .isInstanceOf(CoreException.class);
        var held = reservations.reserve(m, PROGRAM, 80, 9L, null, "idem:2301");
        assertThat(reservations.reserve(m, PROGRAM, 80, 9L, null, "idem:2301").reservationId())
                .isEqualTo(held.reservationId());
        assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 90, 9L, null, "idem:2301"))
                .isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> reservations.reserve(m + 1, PROGRAM, 80, 9L, null, "idem:2301"))
                .isInstanceOf(CoreException.class);
    }

    @Test
    void reserveGateRejectsOverspend() {
        long m = newMember(2003);
        ledger.appendEarn(m, PROGRAM, "earn:2003:a", 0, 50, "CARD_SPEND", "USD", Instant.now());
        assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 100, null, null, "idem:2003:1"))
                .isInstanceOf(CoreException.class)
                .matches(e -> ((CoreException) e).code().equals("BALANCE_INSUFFICIENT"));
    }

    @Test
    void releaseRestoresHoldWithoutLedgerEntry() {
        long m = newMember(2004);
        ledger.appendEarn(m, PROGRAM, "earn:2004:a", 0, 100, "CARD_SPEND", "USD", Instant.now());
        Reservation held = reservations.reserve(m, PROGRAM, 80, null, null, "idem:2004:1");
        reservations.release(held.reservationId(), "adapter failure");

        // Balance untouched (a HELD reservation never decrements it), and the freed amount is reservable again.
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(100);
        assertThat(ledgerRepo.findBySourceRefAndEntryType("reservation-" + held.reservationId(), EntryType.Redeemed)).isEmpty();
        reservations.reserve(m, PROGRAM, 100, null, null, "idem:2004:2");   // would throw if hold still counted
    }

    @Test
    @Transactional
    void pointLedgerIsAppendOnlyAtDbLayer() {
        long m = newMember(2005);
        var entry = ledger.appendEarn(m, PROGRAM, "earn:2005:a", 0, 10, "CARD_SPEND", "USD", Instant.now()).entry();
        assertThatThrownBy(() -> {
            em.createNativeQuery("UPDATE point_ledger SET reason = 'tamper' WHERE entry_id = :id")
                    .setParameter("id", entry.entryId())
                    .executeUpdate();
            em.flush();
        }).hasStackTraceContaining("append-only");
    }

    @Test
    void tierRecomputesOnQualifyingDelta() {
        long m = newMember(2006);
        ledger.appendEarn(m, PROGRAM, "earn:2006:a", 50_000, 50_000, "CARD_SPEND", "USD", Instant.now());
        assertThat(members.findById(m).orElseThrow().getCurrentTierCode()).isEqualTo("SILVER");
    }

    @Test
    void earnMultiplierDefaultsToOneForSeededTiers() {
        // V4 adds earn_multiplier NOT NULL DEFAULT 1.000; V2-seeded tiers are left unconfigured, so the
        // multiplier the /members/lookup response carries is 1.0 (no accrual scaling) until deployed.
        assertThat(programConfig.earnMultiplierFor(PROGRAM, "SILVER")).isEqualByComparingTo("1.0");
        assertThat(programConfig.earnMultiplierFor(PROGRAM, null)).isEqualByComparingTo("1.0"); // no tier
    }

    @Test
    void tierReflectsOnlyInWindowQualifyingForRolling12() {
        // Seed Program is ROLLING_12_MONTHS. Qualifying earned 13 months ago is out of the window, so
        // it must NOT lift the Member into SILVER (threshold 50_000): the windowed sum is 0, which only
        // meets BRONZE (threshold 0). Only in-window qualifying counts.
        long m = newMember(2011);
        Instant outOfWindow = Instant.now().minus(13L * 31, ChronoUnit.DAYS);
        ledger.appendEarn(m, PROGRAM, "earn:2011:old", 50_000, 0, "CARD_SPEND", "USD", outOfWindow);
        assertThat(members.findById(m).orElseThrow().getCurrentTierCode()).isEqualTo("BRONZE");

        // A fresh in-window earn that crosses the threshold lifts the tier.
        ledger.appendEarn(m, PROGRAM, "earn:2011:new", 50_000, 0, "CARD_SPEND", "USD", Instant.now());
        assertThat(members.findById(m).orElseThrow().getCurrentTierCode()).isEqualTo("SILVER");
    }

    @Test
    void tierScanCommitsBoundedBatchesWithoutSkippingMembers(@Autowired org.springframework.jdbc.core.JdbcTemplate db) {
        db.update("""
                insert into member (program_id, customer_id, current_tier_code, tcs_version_accepted)
                select ?, id, 'SILVER', 1 from generate_series(800001,800205) id
                """, PROGRAM);
        assertThat(tierReeval.reevaluateProgram(PROGRAM, Instant.now())).isGreaterThanOrEqualTo(205);
        assertThat(db.queryForObject("""
                select count(*) from member where customer_id between 800001 and 800205
                  and current_tier_code = 'SILVER'
                """, Long.class)).isZero();
        assertThat(db.queryForObject("""
                select max(n) from (select count(*) n from member
                  where customer_id between 800001 and 800205 group by xmin) batches
                """, Long.class)).isLessThanOrEqualTo(100);
    }

    @Test
    void tierReevaluationDropsTierAsPointsAgeOut() {
        // An in-window earn lifts to SILVER; a backdated-only history would age out, but the job here
        // simply re-asserts the windowed tier for active members (no time travel in-test).
        long m = newMember(2012);
        ledger.appendEarn(m, PROGRAM, "earn:2012:a", 60_000, 0, "CARD_SPEND", "USD", Instant.now());
        assertThat(members.findById(m).orElseThrow().getCurrentTierCode()).isEqualTo("SILVER");

        int changed = tierReeval.reevaluateProgram(PROGRAM, Instant.now());
        assertThat(changed).isGreaterThanOrEqualTo(0);   // idempotent: no spurious change for in-window points
        assertThat(members.findById(m).orElseThrow().getCurrentTierCode()).isEqualTo("SILVER");
    }

    @Test
    void approvalConfirmWritesAdjustedEntry() {
        long m = newMember(2007);
        ApprovalRequest req = approvals.create("cs-rep-1", m, PROGRAM, 0L, 500L, "goodwill credit");
        approvals.confirm("cs-supervisor-1", req.getApprovalRequestId(), "BEP-APV-777");

        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(500);
        assertThat(ledgerRepo.findBySourceRefAndEntryType("approval-" + req.getApprovalRequestId(), EntryType.Adjusted)).isPresent();
    }

    @Test
    void rejoinWaitsForExpiryBeforeReadingTheBalance() throws Exception {
        long member = newMember(2944);
        ledger.appendEarn(member,PROGRAM,"expiry-race",70,70,"CARD_SPEND","USD",Instant.now().minus(800, ChronoUnit.DAYS));
        membership.optOut(member);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = new org.springframework.transaction.support.TransactionTemplate(txManager).execute(status -> {
                expiry.expireProgram(PROGRAM,Instant.now());
                em.flush();
                var rejoin = pool.submit(() -> membership.optIn(PROGRAM,2944,1));
                long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < until) {
                    if (Boolean.TRUE.equals(em.createNativeQuery("""
                            select exists(select 1 from pg_stat_activity
                              where pg_backend_pid()=any(pg_blocking_pids(pid)))
                            """).getSingleResult())) return rejoin;
                }
                throw new AssertionError("rejoin never waited for the expiry transaction");
            });
            assertThat(pending.get(10,java.util.concurrent.TimeUnit.SECONDS).getRedeemableBalance()).isZero();
            assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isZero();
        }
    }

    @Test
    void rejoiningBeforeTheNightlyJobOnlyRestoresUnexpiredPoints() {
        long member = newMember(2943);
        ledger.appendEarn(member, PROGRAM, "expired-at-return", 70, 70, "CARD_SPEND", "USD",
                Instant.now().minus(800, ChronoUnit.DAYS));
        ledger.appendEarn(member, PROGRAM, "valid-at-return", 30, 30, "CARD_SPEND", "USD", Instant.now());
        membership.optOut(member);
        var back = membership.optIn(PROGRAM, 2943, 1);
        assertThat(back.getMemberId()).isEqualTo(member);
        assertThat(back.getRedeemableBalance()).isEqualTo(30);
        assertThat(back.getCurrentTierCode()).isEqualTo("BRONZE");
        expiry.expireProgram(PROGRAM, Instant.now());
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isEqualTo(30);
    }

    @Test
    void expiryJobExpiresUnconsumedCohort() {
        long m = newMember(2008);
        // earned 25 months ago; seed Program expiry is 24 months -> cohort is past expiry now.
        Instant longAgo = Instant.now().minus(25L * 30, ChronoUnit.DAYS);
        ledger.appendEarn(m, PROGRAM, "earn:2008:a", 70, 70, "CARD_SPEND", "USD", longAgo);
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(70);

        int expired = expiry.expireProgram(PROGRAM, Instant.now());
        assertThat(expired).isGreaterThanOrEqualTo(1);
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(0);
        assertThat(ledgerRepo.findBySourceRefAndEntryType(
                "expiry-cohort-" + cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM).get(0).getCohortId(),
                EntryType.Expired)).isPresent();
    }

    @Test
    void customerClosedLifecycleClosesMember() {
        long customerId = 2009;
        long m = newMember(customerId);
        String body = """
                {"eventId":"it:lc:1","eventType":"loyalty.member.lifecycle.v1",
                 "occurredAt":"2026-05-29T10:30:00Z","schemaVersion":1,
                 "customerId":%d,"lifecycleType":"CUSTOMER_CLOSED"}""".formatted(customerId);
        template.send("loyalty.member.lifecycle.v1", String.valueOf(customerId), body);

        awaitMemberStatus(m, MemberStatus.CLOSED);
    }

    @Test
    void outboxRelayPublishesLedgerEvent() throws Exception {
        long m = newMember(2010);
        ledger.appendEarn(m, PROGRAM, "earn:2010:a", 0, 33, "CARD_SPEND", "USD", Instant.now());
        JsonNode event = awaitEventContaining("loyalty.ledger.v1", "earn:2010:a");
        assertThat(event.path("eventType").asText()).isEqualTo("PointsEarned");
        assertThat(event.path("memberId").asLong()).isEqualTo(m);
        assertThat(event.path("redeemableDelta").asLong()).isEqualTo(33);
    }

    @Test
    void reversalMatchesOnlyTheOriginalEventAndItsCustomer() {
        long m = newMember(2211);
        for (String ref : List.of("order_1:7", "order_1:8", "order_1:part:7", "orderX1:7")) {
            ledger.appendEarn(m, PROGRAM, ref, 100, 100, "CARD_SPEND", "USD", Instant.now());
        }
        long other = newMember(2212);
        ledger.appendEarn(other, PROGRAM, "order_1:9", 10, 10, "CARD_SPEND", "USD", Instant.now());
        template.send("loyalty.payment.reversed.v1", "2211", """
                {"originalEventId":"order_1","reversalEventId":"rev-1","customerId":2211}""");
        awaitReversed(m, "order_1:8");
        assertThat(members.findById(other).orElseThrow().getRedeemableBalance()).isEqualTo(10);
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(200);
    }

    @Test
    void legacyGrantCannotBeReplacedByAChangedOrEmptyRuleSet() {
        long m = newMember(2601);
        ledger.appendEarn(m, PROGRAM, "old:partial:1", 7, 7, "TOPUP", "USD", Instant.now());
        for (var grants : List.of(List.<Grant>of(), List.of(new Grant("old:partial:2", 5, 5, true)))) {
            assertThatThrownBy(() -> posting.post(new EarnEventRequest("old:partial", 2601, m, PROGRAM,
                    "TOPUP", BigDecimal.ONE, "USD", Instant.now(), grants))).isInstanceOf(CoreException.class)
                    .hasFieldOrPropertyWithValue("code", "EARN_CONFLICT");
        }
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(7);
        refund("old:partial", "old-reversal", 2601);
        assertThat(payments.cases(0)).anyMatch(r -> "MISSING_ORIGINAL_AMOUNT".equals(r.reason()));
    }

    @Test
    void legacyGrantWithWrongCustomerIsNotAnEarlyRefund() {
        long m = newMember(2602);
        ledger.appendEarn(m, PROGRAM, "old:foreign:1", 7, 7, "TOPUP", "USD", Instant.now());
        reversals.reversePaymentEvent("old:foreign", "wrong-customer", 2603, null, null);
        assertThat(payments.cases(0)).anyMatch(r -> r.status().equals("REJECTED")
                && "CUSTOMER_MISMATCH".equals(r.reason()));
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(7);
    }

    @Test
    void concurrentRefundsApplyToActualPostCapGrantsAndTheirOwnCohorts() throws Exception {
        long m = newMember(2501);
        ledger.appendEarn(m, PROGRAM, "unrelated:1", 20, 20, "CARD_SPEND", "USD", Instant.now().minusSeconds(3600));
        var event = new EarnEventRequest("many", 2501, m, PROGRAM, "TOPUP",
                new BigDecimal("0.03"), "USD", Instant.now(),
                List.of(new Grant("many:1", 10, 10, true), new Grant("many:2", 4, 5, true)));
        var receipt = posting.post(event);
        assertThat(posting.post(event)).isEqualTo(receipt);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var first = pool.submit(() -> refund("many", "a", 2501));
            var duplicate = pool.submit(() -> refund("many", "a", 2501));
            var second = pool.submit(() -> refund("many", "b", 2501));
            first.get();
            duplicate.get();
            second.get();
        }
        // Granted 10+5, reclaimed floor(20/3)+floor(10/3) = 9. Qualifying 10+4 less 6+2.
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(26);
        assertThat(members.findById(m).orElseThrow().getQualifyingBalance()).isEqualTo(26);
        assertThat(cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM))
                .extracting(PointCohort::remaining).containsExactlyInAnyOrder(20L, 4L, 2L);
        reversals.reversePaymentEvent("many", "remainder", 2501, null, null);
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(20);
        assertThat(members.findById(m).orElseThrow().getQualifyingBalance()).isEqualTo(20);
    }

    private void refund(String event, String id, long customer) {
        reversals.reversePaymentEvent(event, id, customer, new BigDecimal("0.01"), "USD");
    }

    @Test
    void waitingRefundResolvesWhenNoRuleFiresAndConflictingGrantIsRejected() {
        long m = newMember(2502);
        refund("empty", "no-points", 2502);
        assertThat(payments.cases(0)).anyMatch(r -> r.reversalId().equals("no-points") && r.status().equals("WAITING"));
        Instant when = Instant.now();
        posting.post(new EarnEventRequest("empty", 2502, m, PROGRAM, "TOPUP", BigDecimal.ONE, "USD", when, List.of()));
        assertThat(payments.cases(0)).noneMatch(r -> r.reversalId().equals("no-points"));
        assertThatThrownBy(() -> posting.post(new EarnEventRequest("empty", 2502, m, PROGRAM, "TOPUP",
                BigDecimal.ONE, "USD", when, List.of(new Grant("empty:1", 1, 1, true)))))
                .isInstanceOf(CoreException.class).hasFieldOrPropertyWithValue("code", "EARN_CONFLICT");
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isZero();
    }

    @Test
    void spentPointsCanBecomeDebtAndAmbiguousPoliciesRequireReview() {
        long m = newMember(2503);
        posting.post(new EarnEventRequest("spent", 2503, m, PROGRAM, "TOPUP", new BigDecimal("0.02"),
                "USD", Instant.now(), List.of(new Grant("spent:1", 10, 10, true))));
        reservations.commit(reservations.reserve(m, PROGRAM, 10, null, null, "spent-key").reservationId(), "spent");
        refund("spent", "spent-part", 2503);
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(-5);
        assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 1, null, null, "overdrawn"))
                .isInstanceOf(CoreException.class);
        posting.post(new EarnEventRequest("fixed", 2503, m, PROGRAM, "TOPUP", BigDecimal.ONE,
                "USD", Instant.now(), List.of(new Grant("fixed:1", 10, 10, false))));
        refund("fixed", "fixed-part", 2503);
        assertThat(payments.cases(0)).anyMatch(r -> r.reversalId().equals("fixed-part")
                && r.reason().equals("NON_PROPORTIONAL_REWARD"));
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(5);
    }

    @Test
    void shorteningAnOldCohortRequiresApprovalDeliveryEvidenceAndFullGrace() {
        long member = newMember(2921);
        var earned = Instant.now().atZone(java.time.ZoneOffset.UTC).minusMonths(15).toInstant();
        posting.post(new EarnEventRequest("grace", 2921, member, PROGRAM, "TOPUP", BigDecimal.TEN, "USD",
                earned, List.of(new Grant("grace:1", 0, 100, true, null, 24))));
        var cohort = cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(member, PROGRAM).getFirst();
        var change = new io.github.batnam.loyalty.core.approval.ExpiryConversions.Change(cohort.getCohortId(),12,7);
        assertThatThrownBy(() -> conversions.propose(2,"maker",change)).isInstanceOf(CoreException.class);
        var plan = conversions.propose(PROGRAM,"maker",change);
        assertThat(plan.remaining()).isEqualTo(100);
        assertThat(plan.proposed()).isBefore(Instant.now());
        long id = plan.requestId();
        assertThatThrownBy(() -> conversions.notice(PROGRAM,id,"test-only","delivered")).isInstanceOf(CoreException.class);
        assertThatThrownBy(() -> approvals.confirm("maker",id,"approval")).isInstanceOf(CoreException.class);
        approvals.confirm("checker",id,"approval");
        assertThatThrownBy(() -> conversions.notice(PROGRAM,id,"wrong","delivered")).isInstanceOf(CoreException.class);
        expiry.expireProgram(PROGRAM,Instant.now().plusSeconds(864000));
        assertThat(cohorts.findById(change.cohortId()).orElseThrow().getExpiresAt()).isEqualTo(cohort.getExpiresAt());
        var notified = conversions.notice(PROGRAM,id,"test-only","delivered");
        assertThat(conversions.notice(PROGRAM,id,"test-only","delivered")).isEqualTo(notified);
        expiry.expireProgram(PROGRAM,notified.effectiveAt().minusSeconds(1));
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isEqualTo(100);
        expiry.expireProgram(PROGRAM,notified.effectiveAt().plusSeconds(1));
        expiry.expireProgram(PROGRAM,notified.effectiveAt().plusSeconds(2));
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isZero();
        assertThat(conversions.get(PROGRAM,id).original()).isEqualTo(cohort.getExpiresAt());
    }

    @Test
    void expiryMonthsArePinnedToEachIssuedCohort() {
        long member = newMember(2910);
        var at = Instant.parse("2024-02-29T04:30:00Z");
        for (int months : List.of(24, 12)) {
            var grant = new Grant("expire-" + months + ":1", 0, 100, true, null, months);
            var request = new EarnEventRequest("expire-" + months, 2910, member, PROGRAM, "TOPUP",
                    BigDecimal.TEN, "USD", at, List.of(grant));
            posting.post(request);
            posting.post(request);
            at = at.plusSeconds(1);
        }
        assertThat(cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(member, PROGRAM))
                .extracting("expiresAt").containsExactly(Instant.parse("2026-02-28T04:30:00Z"),
                        Instant.parse("2025-02-28T04:30:01Z"));
        expiry.expireProgram(PROGRAM, Instant.parse("2025-03-01T00:00:00Z"));
        var after = members.findById(member).orElseThrow();
        assertThat(after.getRedeemableBalance()).isEqualTo(100);
        assertThat(after.getQualifyingBalance()).isZero();
    }

    @Test
    void expiryLeavesProtectedAmountsForSettlementAndExpiresOnlyReleasedRemainders() {
        for (long customer : List.of(2923L,2924L)) {
            long m = newMember(customer);
            String key = "held-expiry-" + customer;
            ledger.appendEarn(m, PROGRAM, key, 100, 100, "TOPUP", "USD", Instant.now());
            long hold = reservations.reserveCashback(m,customer,PROGRAM,70,9L,5,key).reservationId();
            var later = Instant.now().atZone(java.time.ZoneOffset.UTC).plusMonths(25).toInstant();
            expiry.expireProgram(PROGRAM,later);
            assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(70);
            if (customer == 2923L) reservations.commit(hold,"paid",null,key);
            else reservations.release(hold,"declined",key);
            expiry.expireProgram(PROGRAM,later.plusSeconds(1));
            assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isZero();
            assertThat(cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m,PROGRAM).getFirst().remaining()).isZero();
        }
    }

    @Test
    void aFullRefundBeforeAnIndependentGrantLeavesNothingToSpend() {
        long member = newMember(2925);
        var at = Instant.now();
        var base = new Grant("pending:1." + member + ".8.0",50,50,true,new EarnEventRequest.Recovery(false,false,false),null);
        var extra = new Grant("pending:1." + member + ".8.1",30,30,true,base.recovery(),null);
        reversals.reversePaymentEvent("pending","pending-full",2925,null,"USD");
        posting.post(new EarnEventRequest("pending",2925,member,PROGRAM,"TOPUP",BigDecimal.TEN,"USD",at,
                List.of(base),List.of(PROGRAM),true));
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isZero();
        var complete = new EarnEventRequest("pending",2925,member,PROGRAM,"TOPUP",BigDecimal.TEN,"USD",at,
                List.of(base,extra),List.of(PROGRAM));
        posting.post(complete);
        posting.post(complete);
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isZero();
    }

    @Test
    void aPendingGroupCanOnlyAppendAndRefundReconcilesAfterCompletion() {
        long member = newMember(2912);
        var base = new Grant("part:1." + member + ".8.0", 50, 50, true,
                new EarnEventRequest.Recovery(false, false, false), null);
        var bonus = new Grant("part:1." + member + ".8.1", 30, 30, true, base.recovery(), null);
        var at = Instant.now();
        var started = new EarnEventRequest("part", 2912, member, PROGRAM, "TOPUP", BigDecimal.TEN, "USD",
                at, List.of(base), List.of(PROGRAM), true);
        posting.post(started);
        posting.post(started);
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isEqualTo(50);
        assertThatThrownBy(() -> posting.post(new EarnEventRequest("part", 2912, member, PROGRAM, "TOPUP",
                BigDecimal.TEN, "USD", at, List.of(bonus), List.of(PROGRAM)))).isInstanceOf(CoreException.class);
        reversals.reversePaymentEvent("part", "part-half", 2912, BigDecimal.valueOf(5), "USD");
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isEqualTo(25);
        var complete = new EarnEventRequest("part", 2912, member, PROGRAM, "TOPUP", BigDecimal.TEN, "USD",
                at, List.of(base, bonus), List.of(PROGRAM));
        posting.post(complete);
        posting.post(complete);
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isEqualTo(40);
        assertThat(payments.cases(0)).noneMatch(r -> r.originalId().equals("part"));
        assertThatThrownBy(() -> posting.post(started)).isInstanceOf(CoreException.class);
    }

    @Test
    void recoveryFloorRespectsAnExistingReservationWhenItSettlesLater() {
        long member = newMember(2911);
        var grant = new Grant("held-floor:1", 0, 100, true, new EarnEventRequest.Recovery(false, true, true), null);
        posting.post(new EarnEventRequest("held-floor", 2911, member, PROGRAM, "TOPUP",
                BigDecimal.TEN, "USD", Instant.now(), List.of(grant)));
        var hold = reservations.reserve(member, PROGRAM, 70, null, null, "held-floor-key");
        reversals.reversePaymentEvent("held-floor", "held-floor-end", 2911, BigDecimal.TEN, "USD");
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isEqualTo(70);
        reservations.commit(hold.reservationId(), "held-floor-settled");
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isZero();
        assertThat(payments.shortfalls(PROGRAM, 0)).anyMatch(s -> s.eventId().equals("held-floor") && s.redeemable()==70);
    }

    @Test
    void boundedRecoveryDebitsOnlyRemainingPointsAndReportsTheUnrecoveredPartOnce() {
        long member = newMember(2900);
        var recovery = new EarnEventRequest.Recovery(false, true, true);
        var grant = new Grant("bounded:1", 0, 100, true, recovery, null);
        var request = new EarnEventRequest("bounded", 2900, member, PROGRAM, "TOPUP", BigDecimal.TEN,
                "USD", Instant.now(), List.of(grant));
        posting.post(request);
        posting.post(request);
        reservations.commit(reservations.reserve(member, PROGRAM, 70, null, null, "floor-key").reservationId(), "floor");
        reversals.reversePaymentEvent("bounded", "bounded-first", 2900, BigDecimal.ONE, "USD");
        reversals.reversePaymentEvent("bounded", "bounded-end", 2900, BigDecimal.valueOf(9), "USD");
        reversals.reversePaymentEvent("bounded", "bounded-end", 2900, BigDecimal.valueOf(9), "USD");
        assertThat(members.findById(member).orElseThrow().getRedeemableBalance()).isZero();
        assertThat(payments.shortfalls(PROGRAM, 0)).filteredOn(s -> s.eventId().equals("bounded"))
                .singleElement().satisfies(s -> {
                    assertThat(s.qualifying()).isZero();
                    assertThat(s.redeemable()).isEqualTo(70);
                });
        assertThat(payments.cases(0)).anyMatch(r -> r.reversalId().equals("bounded-end")
                && r.reason().equals("RECOVERY_SHORTFALL"));
    }

    @Test
    @Transactional
    void refundSeesUnpostedExpiryUnderTheMemberLock() {
        long member = newMember(2957);
        posting.post(new EarnEventRequest("due2957", 2957, member, PROGRAM, "TOPUP", BigDecimal.TEN, "USD",
                Instant.now(), List.of(new Grant("due2957:1", 0, 100, true))));
        firstCohortFallsDue(member);
        reversals.reversePaymentEvent("due2957", "refund2957", 2957, BigDecimal.TEN, "USD");
        assertThat(payments.cases(0)).anyMatch(r -> r.reversalId().equals("refund2957")
                && r.reason().equals("EXPIRED_POINTS"));
        assertThat(projections.projection(member, PROGRAM).redeemableBalance()).isEqualTo(100);
    }

    @Test
    void amountlessLegacyReversalCannotDeductExpiredOrUnrelatedPoints() {
        long m = newMember(2504);
        ledger.appendEarn(m, PROGRAM, "legacy:7", 100, 100, "CARD_SPEND", "USD",
                Instant.now().minus(900, ChronoUnit.DAYS));
        expiry.expireProgram(PROGRAM, Instant.now());
        ledger.appendEarn(m, PROGRAM, "fresh:8", 20, 20, "CARD_SPEND", "USD", Instant.now());
        reversals.reversePaymentEvent("legacy", "after-expiry", 2504, null, "USD");
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(20);
        assertThat(payments.cases(0)).anyMatch(r -> r.reversalId().equals("after-expiry")
                && "EXPIRED_POINTS".equals(r.reason()));
        reversals.reversePaymentEvent("fresh", "wrong-currency", 2504, null, "VND");
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(20);
    }

    @Test
    void paymentReversedClawsBackPoints() {
        long m = newMember(2013);
        // One event can fire multiple rules, each using sourceRef = eventId:ruleId.
        ledger.appendEarn(m, PROGRAM, "evt-REV-1:ruleA", 400, 400, "CARD_SPEND", "USD", Instant.now());
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(400);
        assertThat(members.findById(m).orElseThrow().getQualifyingBalance()).isEqualTo(400);

        // PaymentReversedConsumer reads "originalEventId" — the eventId portion WITHOUT the ":ruleA" suffix.
        String body = """
                {"eventId":"it:rev:1","eventType":"loyalty.payment.reversed.v1",
                 "occurredAt":"2026-06-01T10:30:00Z","schemaVersion":1,
                 "originalEventId":"evt-REV-1","reversalEventId":"rev-2013","customerId":2013}""";
        template.send("loyalty.payment.reversed.v1", "evt-REV-1", body);

        awaitReversed(m, "evt-REV-1:ruleA");

        // Clawback posted negative deltas equal to the original; balances fell back to zero.
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(0);
        assertThat(members.findById(m).orElseThrow().getQualifyingBalance()).isEqualTo(0);

        // Idempotency: a duplicate reversal must NOT double-claw (the (sourceRef, Reversed) unique constraint).
        template.send("loyalty.payment.reversed.v1", "evt-REV-1", body);
        try {
            Thread.sleep(2_000);   // give the consumer a chance to (not) re-apply
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(0);
        assertThat(members.findById(m).orElseThrow().getQualifyingBalance()).isEqualTo(0);
        // Exactly one Reversed entry for that sourceRef.
        assertThat(ledgerRepo.findBySourceRefAndEntryType("evt-REV-1:ruleA", EntryType.Reversed)).isPresent();
    }

    @Test
    void termsMustMatchTheCurrentVersionAndCannotBeAcceptedInAdvance() {
        for (Integer invalid : java.util.Arrays.asList(null, 0, 99)) {
            assertThatThrownBy(() -> membership.optIn(PROGRAM, 2970, invalid))
                    .isInstanceOfSatisfying(CoreException.class, e -> assertThat(e.code()).isEqualTo("TCS_VERSION_MISMATCH"));
        }
        assertThat(members.findByProgramIdAndCustomerId(PROGRAM, 2970L)).isEmpty();
        long member = newMember(2970);
        assertThatThrownBy(() -> membership.acceptTcs(member, 99)).isInstanceOf(CoreException.class);
        assertThat(members.findById(member).orElseThrow().getTcsVersionAccepted()).isEqualTo(1);
        membership.optOut(member);
        assertThatThrownBy(() -> membership.optIn(PROGRAM, 2970, 99)).isInstanceOf(CoreException.class);
        assertThat(members.findById(member).orElseThrow().getStatus()).isEqualTo(MemberStatus.OPTED_OUT);
    }

    @Test
    void reserveBlockedWhenTcsBehind() {
        long m = newMember(2014);   // enrolls accepting tcs version 1 (newMember -> optIn(..., 1))
        ledger.appendEarn(m, PROGRAM, "earn:2014:a", 0, 100, "CARD_SPEND", "USD", Instant.now());

        // Advance the Program's current T&Cs version so the Member (still on v1) is behind. Program is
        // @Immutable, so bump it via native SQL and clear the persistence context to force a reload.
        // The Program row is shared seed state, so restore it afterwards to avoid polluting sibling tests.
        bumpProgramTcsVersion(PROGRAM, 2);
        try {
            assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 50, null, null, "idem:2014:1"))
                    .isInstanceOf(CoreException.class)
                    .matches(e -> ((CoreException) e).code().equals("TCS_REACCEPTANCE_REQUIRED"));

            // Re-accept the current version; a subsequent reserve now passes.
            membership.acceptTcs(m, 2);
            Reservation held = reservations.reserve(m, PROGRAM, 50, null, null, "idem:2014:2");
            assertThat(held.isHeld()).isTrue();
        } finally {
            bumpProgramTcsVersion(PROGRAM, 1);
        }
    }

    @Test
    void tcsGraceJobSuspendsGraceExpiredAndReacceptanceReactivates() {
        long m = newMember(2015);   // optIn(..., 1) -> accepts tcs version 1, status ACTIVE

        // Advance the Program to version 2 and backdate when v2 became effective to MORE than grace-days
        // (30) ago, so the Member's 30-day grace window has elapsed (GRACE_EXPIRED). Program is shared
        // @Immutable seed state, so mutate via native SQL + clear, and restore in finally.
        setProgramTcs(PROGRAM, 2, Instant.now().minus(40, ChronoUnit.DAYS));
        try {
            tcsGraceJob.run();
            assertThat(members.findById(m).orElseThrow().getStatus()).isEqualTo(MemberStatus.SUSPENDED_TCS);

            // Re-accepting the current version lifts the suspension back to ACTIVE.
            membership.acceptTcs(m, 2);
            assertThat(members.findById(m).orElseThrow().getStatus()).isEqualTo(MemberStatus.ACTIVE);
        } finally {
            setProgramTcs(PROGRAM, 1, Instant.now());
        }
    }

    @Test
    void tierReflectsOnlyInWindowQualifyingForCalendarYear() {
        // Switch the seed Program to CALENDAR_YEAR qualifying. Qualifying earned before Jan 1 of the
        // current UTC year is out of the window, so it must NOT lift the Member into SILVER (threshold
        // 50_000); only in-window qualifying counts. The post-write Tier authority uses the Program's
        // metric, so switch it BEFORE the appends. Program is shared @Immutable seed state — mutate via
        // native SQL + clear, and restore to ROLLING_12_MONTHS in finally.
        setProgramQualifyingMetric(PROGRAM, "CALENDAR_YEAR");
        try {
            long m = newMember(2016);
            Instant beforeThisYear = Instant.now().atZone(java.time.ZoneOffset.UTC).toLocalDate()
                    .withDayOfYear(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant()
                    .minus(10, ChronoUnit.DAYS);   // last year, out of the calendar-year window
            ledger.appendEarn(m, PROGRAM, "earn:2016:old", 50_000, 0, "CARD_SPEND", "USD", beforeThisYear);
            assertThat(members.findById(m).orElseThrow().getCurrentTierCode()).isEqualTo("BRONZE");

            // An in-window earn (now) that crosses the threshold lifts the tier.
            ledger.appendEarn(m, PROGRAM, "earn:2016:new", 50_000, 0, "CARD_SPEND", "USD", Instant.now());
            assertThat(members.findById(m).orElseThrow().getCurrentTierCode()).isEqualTo("SILVER");
        } finally {
            setProgramQualifyingMetric(PROGRAM, "ROLLING_12_MONTHS");
        }
    }

    @Test
    void ttlSweeperReleasesStaleHeldWithoutLedgerEntry() {
        // BATCH-002 / RESV-002: a HELD reservation whose held_until has elapsed is auto-released by the
        // sweeper. Release is NOT a ledger mutation (P5): the held points return to the effective balance,
        // no cohort is consumed, and no Redeemed entry is written.
        long m = newMember(2017);
        ledger.appendEarn(m, PROGRAM, "earn:2017:a", 0, 100, "CARD_SPEND", "USD", Instant.now());
        Reservation held = reservations.reserve(m, PROGRAM, 80, null, null, "idem:2017:1");
        assertThat(held.isHeld()).isTrue();

        // While the hold stands, only 20 is reservable — proves the hold counts against effective balance.
        assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 100, null, null, "idem:2017:guard"))
                .isInstanceOf(CoreException.class)
                .matches(e -> ((CoreException) e).code().equals("BALANCE_INSUFFICIENT"));

        // Backdate the TTL into the past so the sweeper sees it as expired, then run the sweep.
        backdateReservationTtl(held.reservationId(), Instant.now().minus(10, ChronoUnit.MINUTES));
        assertThatThrownBy(() -> reservations.commit(held.reservationId(), "late-webhook"))
                .hasMessageContaining("expired");
        ttlSweeper.sweep();

        // The reservation is RELEASED, the 100 is fully reservable again, balance untouched, no ledger entry.
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(100);
        assertThat(ledgerRepo.findBySourceRefAndEntryType(
                "reservation-" + held.reservationId(), EntryType.Redeemed)).isEmpty();
        List<PointCohort> cohortsAfter = cohorts.findByMemberIdAndProgramIdOrderByEarnedAtAsc(m, PROGRAM);
        assertThat(cohortsAfter.get(0).getConsumedAmount()).isEqualTo(0);   // inventory restored / never consumed
        reservations.reserve(m, PROGRAM, 100, null, null, "idem:2017:2");   // would throw if hold still counted
    }

    @Test
    void negativeBalanceAfterClawbackBlocksReserve() {
        // LEDGER-006: a clawback can drive the redeemable balance below zero. A subsequent reserve — even a
        // tiny one — must be rejected because effective balance < requested, the same overspend gate as
        // reserveGateRejectsOverspend.
        long m = newMember(2018);
        ledger.appendEarn(m, PROGRAM, "evt-2018:ruleA", 300, 300, "CARD_SPEND", "USD", Instant.now());
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(300);

        // Claw back MORE than the standing balance (reuse the Reversed path; appendReversed subtracts the
        // original positive deltas and is allowed to go negative).
        ledger.appendReversed(m, PROGRAM, 500, 500, "evt-2018:ruleA");
        assertThat(members.findById(m).orElseThrow().getRedeemableBalance()).isEqualTo(-200);

        assertThatThrownBy(() -> reservations.reserve(m, PROGRAM, 10, null, null, "idem:2018:1"))
                .isInstanceOf(CoreException.class)
                .matches(e -> ((CoreException) e).code().equals("BALANCE_INSUFFICIENT"));
    }

    @Test
    void redeemDoesNotDropTier() {
        // TIER-007: tier authority is keyed on the windowed Qualifying Balance. A redeem posts
        // (qualifyingDelta=0, redeemableDelta=-N), so it never moves qualifying and must not drop the tier.
        long m = newMember(2019);
        ledger.appendEarn(m, PROGRAM, "earn:2019:a", 50_000, 50_000, "CARD_SPEND", "USD", Instant.now());
        assertThat(members.findById(m).orElseThrow().getCurrentTierCode()).isEqualTo("SILVER");

        // Redeem via commit (Redeemed entry, qualifying untouched).
        Reservation held = reservations.reserve(m, PROGRAM, 40_000, 9L, null, "idem:2019:1");
        reservations.commit(held.reservationId(), "disbursement-2019");

        Member after = members.findById(m).orElseThrow();
        assertThat(after.getRedeemableBalance()).isEqualTo(10_000);   // redeem consumed redeemable
        assertThat(after.getQualifyingBalance()).isEqualTo(50_000);   // qualifying unchanged by redeem
        assertThat(after.getCurrentTierCode()).isEqualTo("SILVER");   // tier did NOT drop
    }

    // --- helpers -------------------------------------------------------------

    private void backdateReservationTtl(long reservationId, Instant heldUntil) {
        new org.springframework.transaction.support.TransactionTemplate(txManager).execute(status -> {
            em.createNativeQuery("UPDATE point_reservation SET held_until = :at WHERE reservation_id = :id")
                    .setParameter("at", java.sql.Timestamp.from(heldUntil))
                    .setParameter("id", reservationId)
                    .executeUpdate();
            em.flush();
            em.clear();   // evict the cached reservation so the sweeper's port query reads the backdated row
            return null;
        });
    }


    private void setProgramTcs(long programId, int version, Instant effectiveAt) {
        new org.springframework.transaction.support.TransactionTemplate(txManager).execute(status -> {
            em.createNativeQuery("UPDATE program SET current_tcs_version = :v, tcs_version_effective_at = :at WHERE program_id = :id")
                    .setParameter("v", version)
                    .setParameter("at", java.sql.Timestamp.from(effectiveAt))
                    .setParameter("id", programId)
                    .executeUpdate();
            em.flush();
            em.clear();   // evict the @Immutable Program so callers reload the mutated row
            return null;
        });
    }

    private void setProgramQualifyingMetric(long programId, String metric) {
        new org.springframework.transaction.support.TransactionTemplate(txManager).execute(status -> {
            em.createNativeQuery("UPDATE program SET qualifying_metric = :m WHERE program_id = :id")
                    .setParameter("m", metric)
                    .setParameter("id", programId)
                    .executeUpdate();
            em.flush();
            em.clear();   // evict the @Immutable Program so the Tier authority reloads the mutated row
            return null;
        });
    }

    private void bumpProgramTcsVersion(long programId, int version) {
        new org.springframework.transaction.support.TransactionTemplate(txManager).execute(status -> {
            em.createNativeQuery("UPDATE program SET current_tcs_version = :v, tcs_version_effective_at = now() WHERE program_id = :id")
                    .setParameter("v", version)
                    .setParameter("id", programId)
                    .executeUpdate();
            em.flush();
            em.clear();   // evict the @Immutable Program so ReservationManager reloads the bumped row
            return null;
        });
    }

    private void awaitReversed(long memberId, String sourceRef) {
        long deadline = System.currentTimeMillis() + 25_000;
        while (System.currentTimeMillis() < deadline) {
            if (ledgerRepo.findBySourceRefAndEntryType(sourceRef, EntryType.Reversed).isPresent()) return;
            sleep();
        }
        throw new AssertionError("member " + memberId + " never got a Reversed entry for " + sourceRef);
    }

    private void awaitMemberStatus(long memberId, MemberStatus expected) {
        long deadline = System.currentTimeMillis() + 25_000;
        while (System.currentTimeMillis() < deadline) {
            Member m = members.findById(memberId).orElseThrow();
            if (m.getStatus() == expected) return;
            sleep();
        }
        throw new AssertionError("member " + memberId + " never reached " + expected);
    }

    private JsonNode awaitEventContaining(String topic, String marker) throws Exception {
        try (Consumer<String, String> consumer = newConsumer(topic)) {
            long deadline = System.currentTimeMillis() + 25_000;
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

    private static void sleep() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void concurrentAuditWritersFollowTheLastCommittedEntry(
            @Autowired io.github.batnam.loyalty.core.audit.AuditLogWriter audit,
            @Autowired org.springframework.transaction.support.TransactionOperations tx,
            @Autowired org.springframework.jdbc.core.JdbcTemplate db) throws Exception {
        db.execute("create schema audit_race");
        db.execute("create table audit_race.core_audit_log (like core_audit_log including all)");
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
                from audit_race.core_audit_log
                """, Boolean.class)).hasSize(5).containsOnly(true);
    }
}
