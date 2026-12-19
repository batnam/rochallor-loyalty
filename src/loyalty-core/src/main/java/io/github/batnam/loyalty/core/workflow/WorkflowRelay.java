package io.github.batnam.loyalty.core.workflow;

import io.github.batnam.loyalty.core.approval.ActivationClient;
import io.github.batnam.loyalty.core.workflow.RuleWorkflows.Case;
import io.github.batnam.loyalty.core.workflow.RuleWorkflows.Owner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.Map;

@Component
public class WorkflowRelay {
    record Instance(String id, String definitionId, int definitionVersion, String businessKey, String status,
                    List<String> currentStepIds, Map<String, Object> variables) {}
    record Step(String id, String instanceId, String stepId, String stepType, String status, int attemptNumber) {}
    record Page(Integer total, List<Instance> items) {}
    record History(List<Step> items) {}

    private final ActivationClient activations;
    private final RuleWorkflows cases;
    private final Map<Owner,RestClient> clients = new java.util.EnumMap<>(Owner.class);

    public WorkflowRelay(RuleWorkflows cases, ActivationClient activations, @Value("${bank.workflow.key:}") String key,
                         @Value("${bank.workflow.rochallor:}") String rochallor,
                         @Value("${bank.workflow.bpm:}") String bpm,
                         @Value("${bank.workflow.rochallor-key:}") String engineKey,
                         @Value("${bank.workflow.bpm-key:}") String bpmKey) {
        this.activations = activations;
        this.cases = cases;
        if (key.isBlank()) return;
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(2000);
        if (key.equals(engineKey) || key.equals(bpmKey) || !bpmKey.isBlank() && bpmKey.equals(engineKey))
            throw new IllegalArgumentException("workflow credentials must be distinct");
        Map.of(Owner.ROCHALLOR, rochallor, Owner.BPM, bpm).forEach((owner, url) -> {
            var credential = owner == Owner.ROCHALLOR ? engineKey : bpmKey;
            if (!url.isBlank() && !credential.isBlank()) clients.put(owner, RestClient.builder().baseUrl(url + "/v1/instances")
                    .defaultHeader("X-Service-Key", credential).requestFactory(factory).build());
        });
    }

    /** An orchestrated case must still be parked at the assigned WAIT. No DB transaction spans this check. */
    public void requireOpen(long requestId) {
        var pending = cases.find(requestId).stream()
                .filter(it -> it.mode() == RuleWorkflows.Mode.COORDINATE && "PENDING".equals(it.decision()))
                .findFirst();
        if (pending.isEmpty()) return;
        var item = pending.get();
        var client = clients.get(item.owner());
        if (client != null && "WAITING".equals(item.state())) {
            try {
                if (reconcile(client, item)) return;
            } catch (RestClientException unavailable) {
                cases.update(item, item.state(), null, null, "UNAVAILABLE");
            }
        }
        throw io.github.batnam.loyalty.core.error.CoreException.conflict(
                "WORKFLOW_NOT_READY", "wait for the assigned coordinator");
    }

    void tick() {
        if (clients.isEmpty()) return;
        for (Case item : cases.find(null)) {
            try {
                var client = clients.get(item.owner());
                if (client == null) throw new RestClientException("missing route");
                advance(client, item);
            } catch (RestClientException unavailable) {
                cases.update(item, item.state(), null, null, "UNAVAILABLE");
            }
        }
    }

    private void advance(RestClient client, Case item) {
        if (item.state().equals("STARTING") || item.state().equals("QUEUED")) {
            // The engine's uniqueness constraint ends when the instance terminates.
            // Total includes every page and completed instances. Never start again on ambiguity.
            var page = client.get().uri("?definitionId={definition}&businessKey={key}",
                    item.definitionId(), item.businessKey()).retrieve().body(Page.class);
            if (page == null || page.total() == null) throw new RestClientException("incomplete instance list");
            if (page.total() == 1 && page.items() != null && page.items().size() == 1) {
                link(client, item, page.items().getFirst());
                return;
            }
            if (page.total() != 0 || page.items() != null && !page.items().isEmpty()) {
                cases.update(item, "REVIEW", null, null, "AMBIGUOUS_INSTANCE");
                return;
            }
            if (item.state().equals("STARTING")) {
                cases.update(item, "STARTING", null, null, "START_UNKNOWN");
                return;
            }
            // A failed lookup above leaves the event QUEUED. Persist STARTING before the only POST.
        } else if (item.state().equals("WAITING")) {
            reconcile(client, item);
            return;
        }
        if (!item.state().equals("QUEUED") || !cases.update(item, "STARTING", null, null, null)) return;
        var current = cases.get(item.programId(), item.requestId());
        var instance = client.post().body(Map.of("definitionId", item.definitionId(),
                "definitionVersion", item.version(), "businessKey", item.businessKey(),
                "variables", Map.of("reference", item.businessKey()))).retrieve().body(Instance.class);
        link(client, current, instance);
    }

    private boolean reconcile(RestClient client, Case item) {
        var instance = client.get().uri("/{id}", item.instanceId()).retrieve().body(Instance.class);
        var history = client.get().uri("/{id}/history", item.instanceId()).retrieve().body(History.class);
        if (instance == null || !item.instanceId().equals(instance.id()) || history == null
                || !item.definitionId().equals(instance.definitionId()) || item.version() != instance.definitionVersion()
                || !item.businessKey().equals(instance.businessKey()) || history.items() == null
                || history.items().isEmpty() || !item.stepExecution().equals(history.items().getFirst().id())
                || !item.instanceId().equals(history.items().getFirst().instanceId())
                || !"decision".equals(history.items().getFirst().stepId())) {
            cases.update(item, "REVIEW", null, null, "LINK_MISMATCH");
            return false;
        }
        boolean applied = "APPLIED".equals(item.decision());
        boolean decided = applied || "REJECTED".equals(item.decision());
        if ("REVIEW".equals(item.decision())
                || applied && !activations.ruleReceipt(item.programId(), item.ruleId(), item.requestId())) {
            cases.update(item, "REVIEW", null, null, "ACTIVATION_CONFLICT");
            return false;
        }
        var steps = history.items();
        var result = Map.of("reference", item.businessKey(), "event", item.eventId(), "result", item.decision());
        if ("COMPLETED".equals(instance.status()) && decided && result.equals(instance.variables())
                && steps.size() == 2 && "WAIT".equals(steps.getFirst().stepType())
                && "END".equals(steps.getLast().stepType()) && "done".equals(steps.getLast().stepId())
                && steps.stream().allMatch(s -> item.instanceId().equals(s.instanceId())
                        && s.attemptNumber() == 1 && "COMPLETED".equals(s.status()))) {
            cases.update(item, "MATCHED", null, null, null);
        } else if (atWait(item, instance, history)) {
            // A missing response is ambiguous. Even after 204 read history on the next tick.
            if (decided) client.post().uri("/{id}/signals/decision", instance.id()).body(result)
                    .retrieve().toBodilessEntity();
            return cases.update(item, "WAITING", null, null, null);
        } else {
            cases.update(item, "REVIEW", null, null, "UNEXPECTED_HISTORY");
        }
        return false;
    }

    private boolean atWait(Case item, Instance instance, History history) {
        if (!"WAITING".equals(instance.status()) || !List.of("decision").equals(instance.currentStepIds())
                || !Map.of("reference", item.businessKey()).equals(instance.variables())
                || history == null || history.items() == null || history.items().size() != 1) return false;
        var step = history.items().getFirst();
        return step != null && step.id() != null && instance.id().equals(step.instanceId())
                && "decision".equals(step.stepId()) && "WAIT".equals(step.stepType())
                && step.attemptNumber() == 1 && "RUNNING".equals(step.status());
    }

    private void link(RestClient client, Case item, Instance instance) {
        if (instance == null || instance.id() == null || !instance.id().matches("[A-Za-z0-9_-]{1,128}")
                || !item.definitionId().equals(instance.definitionId()) || item.version() != instance.definitionVersion()
                || !item.businessKey().equals(instance.businessKey())) {
            cases.update(item, "REVIEW", null, null, "INSTANCE_MISMATCH");
            return;
        }
        var history = client.get().uri("/{id}/history", instance.id()).retrieve().body(History.class);
        if (atWait(item, instance, history)) {
            cases.update(item, "WAITING", instance.id(), history.items().getFirst().id(), null);
            return;
        }
        cases.update(item, "REVIEW", instance.id(), null, "UNEXPECTED_HISTORY");
    }
}
