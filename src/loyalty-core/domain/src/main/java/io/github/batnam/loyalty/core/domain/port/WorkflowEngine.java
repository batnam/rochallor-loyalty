package io.github.batnam.loyalty.core.domain.port;

import java.util.List;
import java.util.Map;

/** Evidence required to coordinate a rule proposal with its pinned provider. */
public interface WorkflowEngine {
    record Instance(String id, String definitionId, int definitionVersion, String businessKey, String status,
                    List<String> currentStepIds, Map<String, Object> variables) {}
    record Step(String id, String instanceId, String stepId, String stepType, String status, int attemptNumber) {}
    record Page(Integer total, List<Instance> items) {}
    record History(List<Step> items) {}

    Page find(String definition, String businessKey);
    Instance start(String definition, int version, String businessKey);
    Instance get(String id);
    History history(String id);
    void decide(String id, Map<String, String> result);
}
