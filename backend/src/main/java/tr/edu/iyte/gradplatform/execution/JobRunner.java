package tr.edu.iyte.gradplatform.execution;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.workflow.*;

@Component
class JobRunner {
    private static final Logger log = LoggerFactory.getLogger(JobRunner.class);
    private static final int FAILURE_ATTEMPTS = 3;
    private final ExecutionState state;
    private final StageInvoker invoker;
    private final java.util.concurrent.Semaphore largeJob = new java.util.concurrent.Semaphore(1, true);

    JobRunner(ExecutionState state, StageInvoker invoker) {
        this.state = state;
        this.invoker = invoker;
    }

    @Transactional(propagation = Propagation.NEVER)
    void run(UUID jobId) {
        boolean acquired = false;
        var claim = new ExecutionState.Claim(jobId);
        SubmissionBinder.Binding binding = null;
        try {
            var snapshot = state.snapshot(jobId).orElseThrow(() -> new ExecutionInvariant("Missing snapshot"));
            binding = snapshot.binding();
            // Hold the large-input permit before claiming so the waiting job stays QUEUED.
            if (binding.inputs().values().stream().anyMatch(DataReference::requiresLargeInputPermit)) {
                largeJob.acquire();
                acquired = true;
            }
            if (state.claim(claim)) execute(jobId, claim, binding);
        } catch (InterruptedException shutdown) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            log.warn("Could not load or claim job {}", jobId, failure);
            recordFailure(jobId, claim, binding, FailureCode.EXECUTION_INFRASTRUCTURE_FAILED);
        } finally {
            if (acquired) largeJob.release();
        }
    }

    private void recordFailure(UUID jobId, ExecutionState.Claim claim, SubmissionBinder.Binding binding,
                               FailureCode reason) {
        for (int attempt = 1; attempt <= FAILURE_ATTEMPTS; attempt++) {
            try {
                state.recordFailure(claim, binding, reason);
                return;
            } catch (RuntimeException unavailable) {
                if (attempt == FAILURE_ATTEMPTS) {
                    log.error("Unresolved job {} after {} failure recording attempts ({})",
                            jobId, attempt, reason, unavailable);
                } else {
                    log.warn("Retrying failure recording for job {} after attempt {}", jobId, attempt, unavailable);
                }
            }
        }
    }

    private void execute(UUID jobId, ExecutionState.Claim claim, SubmissionBinder.Binding binding) {
        String running = null;
        try {
            var graph = binding.definition();
            var plan = state.plan(jobId);
            ExecutionInvariant.require(!plan.isEmpty() && !graph.results().isEmpty()
                    && plan.equals(JobSubmissionService.plan(graph)), "Invalid persisted plan");
            var stages = graph.stages().stream().collect(Collectors.toMap(PipelineStage::id, stage -> stage));
            var incoming = graph.edges().stream().collect(Collectors.groupingBy(edge -> edge.target().stageId()));
            var external = graph.inputs().stream().collect(Collectors.groupingBy(input -> input.target().stageId()));
            var usedOutputs = new HashSet<PortReference>();
            graph.edges().forEach(edge -> usedOutputs.add(edge.source()));
            graph.results().forEach(result -> usedOutputs.add(result.source()));
            var committed = new HashMap<PortReference, DataReference>();

            for (var id : plan) {
                var edges = incoming.getOrDefault(id, List.of());
                state.startStage(jobId, id, edges, committed);
                running = id;
                ExecutionInvariant.require(binding.stages().get(id) != null, "Missing stage binding");

                var inputs = new HashMap<String, DataReference>();
                for (var input : external.getOrDefault(id, List.of())) {
                    var ref = binding.inputs().get(input.name());
                    if (ref != null) {
                        inputs.put(input.target().portName(), ref);
                    }
                }
                for (var edge : edges) {
                    inputs.put(edge.target().portName(), committed.get(edge.source()));
                }

                var outputs = invoker.invoke(jobId, stages.get(id), binding, inputs, usedOutputs,
                        percent -> state.reportProgress(jobId, id, percent));
                if (id.equals(plan.getLast())) {
                    var results = invoker.resolveResults(graph.results(), id, outputs, committed);
                    state.completeStage(jobId, id, outputs, results);
                } else {
                    state.completeStage(jobId, id, outputs, Map.of());
                }
                running = null;
                outputs.forEach((port, ref) -> committed.put(new PortReference(id, port), ref));
            }
        } catch (Exception failure) {
            var reason = FailureCode.classify(failure);
            log.warn("Job {} failed with {} at stage {}", jobId, reason, running, failure);
            recordFailure(jobId, claim, binding, reason);
        } catch (Error fatal) {
            try {
                log.error("Job {} aborted with fatal error at stage {}", jobId, running, fatal);
                recordFailure(jobId, claim, binding, FailureCode.PLUGIN_EXECUTION_FAILED);
            } catch (Throwable ignored) {
                // Preserve the original fatal error if cleanup also fails.
            }
            throw fatal;
        }
    }
}
