package io.github.batnam.loyalty.redemption.workflow;

import com.batnam.rochallor_engine.workflow_sdk_java.client.RestEngineClient;
import com.batnam.rochallor_engine.workflow_sdk_java.handler.HandlerRegistry;
import com.batnam.rochallor_engine.workflow_sdk_java.runner.Runner;
import io.github.batnam.loyalty.redemption.saga.VoucherSettlement;
import io.github.batnam.loyalty.redemption.saga.VoucherWorkflows;
import io.github.batnam.loyalty.redemption.saga.VoucherWorkflows.Pending;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** REST starts and signals the wait. The official worker SDK owns claim, completion and job retry. */
@Component
@ConditionalOnProperty("redemption.workflow.url")
public class RochallorVoucherAdapter {
    private static final Logger log = LoggerFactory.getLogger(RochallorVoucherAdapter.class);
    private static final String DEFINITION = "loyalty-voucher";
    private final RestClient http;
    private final VoucherWorkflows workflows;
    private final Runner worker;

    public RochallorVoucherAdapter(@Value("${redemption.workflow.url}") String url,
                                   VoucherWorkflows workflows, VoucherSettlement settlement) {
        this.workflows = workflows;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(2000);
        http = RestClient.builder().baseUrl(url + "/v1/instances").requestFactory(factory).build();
        var handlers = new HandlerRegistry();
        for (String action : List.of("commit", "release")) {
            handlers.register("loyalty.voucher." + action, job -> {
                UUID reference = UUID.fromString((String) job.get("reference").orElseThrow());
                settlement.settleVoucher(reference, job.instanceId(), action.equals("commit"));
                return Map.of();
            });
        }
        worker = new Runner("voucher-" + UUID.randomUUID(), 4, 250, new RestEngineClient(url), handlers);
    }

    @PostConstruct
    void start() { worker.start(); }

    @PreDestroy
    void stop() { worker.stop(10); }

    record Instance(String id, String definitionId, int definitionVersion, String businessKey, String status,
                    List<String> currentStepIds, Map<String, Object> variables) {}
    record Page(Integer total, List<Instance> items) {}

    @Scheduled(scheduler = "voucherScheduler", fixedDelay = 250)
    public void relay() {
        for (Pending pending : workflows.claim()) {
            try {
                if (pending.instanceId() == null) startOrRecover(pending);
                else signal(pending);
            } catch (RuntimeException unavailable) {
                log.warn("Pending voucher workflow reference={} cause={}",
                        pending.reference(), unavailable.getClass().getSimpleName());
            }
        }
    }

    private void startOrRecover(Pending pending) {
        String key = pending.reference().toString();
        var page = http.get().uri("?definitionId={definition}&businessKey={key}", DEFINITION, key)
                .retrieve().body(Page.class);
        // An unlinked instance can only be at the initial WAIT. It has no automatic timeout.
        Instance instance;
        if (page == null || page.total() == null) throw new IllegalStateException("Incomplete instance list");
        if (page.total() == 0 && (page.items() == null || page.items().isEmpty())) {
            instance = http.post().body(Map.of("definitionId", DEFINITION, "definitionVersion", pending.version(),
                    "businessKey", key, "variables", Map.of("reference", key))).retrieve().body(Instance.class);
        } else if (page.total() == 1 && page.items() != null && page.items().size() == 1) {
            instance = page.items().getFirst();
        } else {
            throw new IllegalStateException("Ambiguous voucher instance");
        }
        verify(pending, instance);
        if (!waiting(instance)) throw new IllegalStateException("Expected voucher WAIT");
        workflows.link(pending.reference(), instance.id());
    }

    private void signal(Pending pending) {
        var instance = http.get().uri("/{id}", pending.instanceId()).retrieve().body(Instance.class);
        verify(pending, instance);
        if (waiting(instance)) {
            http.post().uri("/{id}/signals/outcome", pending.instanceId())
                    .body(Map.of("result", pending.outcome())).retrieve().toBodilessEntity();
        } else if (!pending.outcome().equals(instance.variables().get("result"))) {
            throw new IllegalStateException("Unconfirmed voucher signal");
        }
        workflows.signalled(pending.reference());
    }

    private static boolean waiting(Instance instance) {
        return "WAITING".equals(instance.status()) && List.of("outcome").equals(instance.currentStepIds());
    }

    private static void verify(Pending pending, Instance instance) {
        String reference = pending.reference().toString();
        if (instance == null || instance.id() == null || !DEFINITION.equals(instance.definitionId())
                || instance.definitionVersion() != pending.version() || !reference.equals(instance.businessKey())
                || !reference.equals(instance.variables().get("reference"))
                || pending.instanceId() != null && !pending.instanceId().equals(instance.id())) {
            throw new IllegalStateException("Mismatched voucher instance");
        }
    }
}
