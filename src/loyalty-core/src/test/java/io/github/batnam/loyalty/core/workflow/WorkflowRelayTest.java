package io.github.batnam.loyalty.core.workflow;

import com.sun.net.httpserver.HttpServer;
import io.github.batnam.loyalty.core.approval.ActivationClient;
import io.github.batnam.loyalty.core.error.CoreException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkflowRelayTest {
    private final RuleWorkflows cases = mock(RuleWorkflows.class);
    private final AtomicInteger posts = new AtomicInteger();
    private HttpServer provider;
    private WorkflowRelay relay;

    @BeforeEach
    void start() throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.start();
        relay = new WorkflowRelay(cases, mock(ActivationClient.class), "service",
                "http://127.0.0.1:" + provider.getAddress().getPort(), "", "engine", "");
    }

    @AfterEach
    void stop() {
        provider.stop(0);
    }

    private void reply(String path, String body) {
        provider.createContext("/v1/instances" + path, exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) posts.incrementAndGet();
            var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
        });
    }

    private RuleWorkflows.Case pending(String state, String instance, String step) {
        return new RuleWorkflows.Case(1, 1, RuleWorkflows.Mode.COORDINATE, RuleWorkflows.Owner.ROCHALLOR,
                "loyalty-rule", 1, "ref", instance, state, "PENDING", 5, 1, "policy", "event", step, null, false);
    }

    @ParameterizedTest
    @CsvSource({"0,STARTING,START_UNKNOWN", "1,REVIEW,INSTANCE_MISMATCH", "2,REVIEW,AMBIGUOUS_INSTANCE"})
    void neverStartsAgainAfterAmbiguousPost(int total, String state, String error) {
        var item = pending("STARTING", null, null);
        when(cases.find(null)).thenReturn(List.of(item));
        // Only the first page is visible. A single row with the wrong pinned version is also unsafe.
        String page = """
                [{"id":"inst","definitionId":"loyalty-rule","definitionVersion":2,"businessKey":"ref",
                  "status":"WAITING","currentStepIds":["decision"],"variables":{"reference":"ref"}}]
                """;
        reply("", """
                {"total":%d,"items":%s}
                """.formatted(total, total == 0 ? "[]" : page));
        relay.tick();
        verify(cases).update(item, state, null, null, error);
        assertThat(posts).hasValue(0);
    }

    @ParameterizedTest
    @CsvSource({"WAIT,2", "USER_TASK,1"})
    void mismatchedHistoryCannotAuthorizeChecker(String stepType, int attempt) {
        var item = pending("WAITING", "inst", "exec");
        when(cases.find(1L)).thenReturn(List.of(item));
        reply("/inst", """
                {"id":"inst","definitionId":"loyalty-rule","definitionVersion":1,"businessKey":"ref",
                 "status":"WAITING","currentStepIds":["decision"],"variables":{"reference":"ref"}}
                """);
        reply("/inst/history", """
                {"items":[{"id":"exec","instanceId":"inst","stepId":"decision","stepType":"%s",
                  "status":"RUNNING","attemptNumber":%d}]}
                """.formatted(stepType, attempt));
        assertThatThrownBy(() -> relay.requireOpen(1)).isInstanceOf(CoreException.class);
        verify(cases).update(item, "REVIEW", null, null, "UNEXPECTED_HISTORY");
        assertThat(posts).hasValue(0);
    }
}
