package io.github.batnam.loyalty.core.approval;

import com.sun.net.httpserver.HttpServer;
import io.github.batnam.loyalty.core.audit.AuditLogWriter;
import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.workflow.RuleWorkflows;
import io.github.batnam.loyalty.core.workflow.WorkflowRelay;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ActivationClientTest {
    private final ApprovalRepository approvals = mock();
    private final AtomicInteger patches = new AtomicInteger();
    private HttpServer owner;
    private ActivationClient client;
    private ApprovalRequestStore store;
    private volatile String current;
    private volatile String reply;
    private volatile int status = 200;

    @BeforeEach
    void start() throws IOException {
        owner = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        owner.start();
        String url = "http://127.0.0.1:" + owner.getAddress().getPort();
        client = new ActivationClient(url, url);
        store = new ApprovalRequestStore(approvals, null, mock(AuditLogWriter.class), null, client,
                TransactionOperations.withoutTransaction(), mock(BankDecisionVerifier.class), null,
                mock(RuleWorkflows.class), mock(WorkflowRelay.class));
    }

    @AfterEach
    void stop() {
        owner.stop(0);
    }

    private ApprovalRequest submit(String type, String path, String id, String version) {
        current = """
                {"programId":1,"%s":5,"%s":1,"status":"DRAFT","dslJson":{"dslVersion":2,"points":5}}
                """.formatted(id, version);
        reply = current.replace("\"DRAFT\"", "\"ACTIVE\",\"activationRequestId\":42");
        owner.createContext("/" + path + "/5", exchange -> {
            boolean patch = exchange.getRequestMethod().equals("PATCH");
            if (patch) patches.incrementAndGet();
            byte[] bytes = (patch ? reply : current).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(patch ? status : 200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        var request = store.requestActivation("maker", type, 5, null, 1);
        ReflectionTestUtils.setField(request, "approvalRequestId", 42L);
        when(approvals.findByApprovalRequestId(42L)).thenReturn(Optional.of(request));
        return request;
    }

    @ParameterizedTest
    @CsvSource({"RULE_ACTIVATION,rules,ruleId,version", "REWARD_CHANGE,rewards,rewardId,rewardRevision",
            "FACT_UPGRADE,fact-upgrades,upgradeId,version"})
    void lostResponseResumesFromReceiptWithoutAnotherPatch(String type, String path, String id, String version) {
        var request = submit(type, path, id, version);
        status = 503;
        assertThatThrownBy(() -> store.confirm("checker", 42, "proof"))
                .isInstanceOfSatisfying(CoreException.class, e -> assertThat(e.code()).isEqualTo("ACTIVATION_PENDING"));
        assertThat(request.getStatus()).isEqualTo(ApprovalStatus.APPLYING);
        current = reply;
        assertThatThrownBy(() -> store.confirm("other", 42, "proof")).isInstanceOf(CoreException.class);
        assertThat(store.confirm("checker", 42, "proof").getStatus()).isEqualTo(ApprovalStatus.APPLIED);
        assertThat(patches).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({"RULE_ACTIVATION,rules,ruleId,version", "REWARD_CHANGE,rewards,rewardId,rewardRevision",
            "FACT_UPGRADE,fact-upgrades,upgradeId,version"})
    void successfulPatchForAnotherTargetRequiresReview(String type, String path, String id, String version) {
        submit(type, path, id, version);
        reply = reply.replace("\"" + id + "\":5", "\"" + id + "\":6");
        assertThat(store.confirm("checker", 42, "proof").getStatus()).isEqualTo(ApprovalStatus.REVIEW);
    }

    @Test
    void ruleContentIsPinnedThroughActivationAndWorkflowReconciliation() {
        var request = submit("RULE_ACTIVATION", "rules", "ruleId", "version");
        String policy = (String) request.getRequirements().get("policyVersion");
        current = current.replace("\"points\":5", "\"points\":6");
        assertThatThrownBy(() -> store.confirm("checker", 42, "proof"))
                .isInstanceOfSatisfying(CoreException.class, e -> assertThat(e.code()).isEqualTo("STALE_VERSION"));
        assertThat(request.getStatus()).isEqualTo(ApprovalStatus.PENDING);
        assertThat(patches).hasValue(0);
        current = reply.replace("\"ACTIVE\"", "\"ACTIVE\",\"effectiveFrom\":\"2026-01-01T00:00:00Z\"");
        assertThat(client.ruleReceipt(1, 5, 1, 42, policy)).isTrue();
        current = current.replace("\"points\":5", "\"points\":6");
        assertThat(client.ruleReceipt(1, 5, 1, 42, policy)).isFalse();
        request.beginActivation("checker", "proof");
        assertThat(store.confirm("checker", 42, "proof").getStatus()).isEqualTo(ApprovalStatus.REVIEW);
    }

    @Test
    void laterRewardRevisionRequiresOwnerConfirmationOfPriorReceipt() {
        var request = submit("REWARD_CHANGE", "rewards", "rewardId", "rewardRevision");
        request.beginActivation("checker", "proof");
        current = reply = reply.replace("\"rewardRevision\":1", "\"rewardRevision\":2")
                .replace("\"activationRequestId\":42", "\"activationRequestId\":43");
        assertThat(store.confirm("checker", 42, "proof").getStatus()).isEqualTo(ApprovalStatus.APPLIED);
        assertThat(patches).hasValue(1);
    }
}
