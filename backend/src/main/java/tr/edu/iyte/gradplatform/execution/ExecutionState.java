package tr.edu.iyte.gradplatform.execution;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.execution.SubmissionBinder.Binding;
import tr.edu.iyte.gradplatform.workflow.PipelineEdge;
import tr.edu.iyte.gradplatform.workflow.PipelineResult;
import tr.edu.iyte.gradplatform.workflow.PortReference;

@Service
public class ExecutionState {
    public record Snapshot(UUID id, Instant createdAt, Binding binding) {}

    private final ExecutionStateRepository repository;

    ExecutionState(ExecutionStateRepository repository) {
        this.repository = repository;
    }

    /** Persist a validated submission and its supplied plan without resolving any plugins again. */
    @Transactional
    UUID create(Binding binding, List<String> plan) {
        var order = List.copyOf(plan);
        validatePlan(binding, order);
        var snapshotId = UUID.randomUUID();
        var jobId = UUID.randomUUID();
        repository.insertSnapshot(snapshotId, binding);
        repository.insertJob(jobId, snapshotId, order);
        return jobId;
    }

    public record ProjectRun(UUID projectId, UUID requestId, Long draftVersion, UUID replayOf, Map<String, String> labels) {}

    @Transactional
    UUID create(Binding binding, List<String> plan, ProjectRun run) {
        repository.requireProjectForSubmission(run.projectId());
        UUID job = create(binding, plan);
        repository.link(job, run, binding);
        return job;
    }

    private static void validatePlan(Binding binding, List<String> order) {
        var positions = new HashMap<String, Integer>();
        for (int i = 0; i < order.size(); i++) {
            if (positions.put(order.get(i), i) != null) {
                throw new IllegalArgumentException("Duplicate stage in plan");
            }
        }
        var graph = binding.definition();
        var graphIds = new HashSet<String>();
        graph.stages().forEach(stage -> graphIds.add(stage.id()));
        if (order.isEmpty() || order.size() != graph.stages().size()
                || !positions.keySet().equals(binding.stages().keySet())
                || !positions.keySet().equals(graphIds)) {
            throw new IllegalArgumentException("Expected one plan position per bound stage");
        }
        for (var edge : graph.edges()) {
            if (positions.get(edge.source().stageId()) >= positions.get(edge.target().stageId())) {
                throw new IllegalArgumentException("Plan violates dependency " + edge.id());
            }
        }
    }

    @Transactional
    void reconcileInterruptedJobs() {
        repository.reconcileInterruptedJobs();
    }

    // A job can leave QUEUED only once. Retain the database's start time before
    // commit so an ambiguous commit can still be matched to this invocation.
    static final class Claim {
        private final UUID jobId;
        private Instant startedAt;

        Claim(UUID jobId) {
            this.jobId = jobId;
        }
    }

    @Transactional
    boolean claim(Claim claim) {
        claim.startedAt = repository.claim(claim.jobId).orElse(null);
        return claim.startedAt != null;
    }

    @Transactional
    boolean failAdmission(UUID jobId) {
        return repository.failQueued(jobId, FailureCode.EXECUTOR_ADMISSION_FAILED);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void recordFailure(Claim claim, Binding binding, FailureCode reason) {
        // Always re-read under the job lock. A stage start, success or failure
        // may have committed even when the worker received an exception.
        repository.lockUnfinished(claim.jobId).ifPresent(current -> {
            if (current.startedAt() == null) {
                repository.failQueued(claim.jobId, reason);
            } else if (current.startedAt().equals(claim.startedAt)) {
                String stage = current.stageId();
                repository.failRunning(claim.jobId, stage, stage == null ? null : binding.stages().get(stage), reason);
            }
        });
    }

    @Transactional(readOnly = true)
    List<String> plan(UUID jobId) {
        return repository.plan(jobId);
    }

    @Transactional
    void startStage(UUID jobId, String stageId, List<PipelineEdge> incoming, Map<PortReference, DataReference> outputs) {
        for (var edge : incoming) {
            var ref = outputs.get(edge.source());
            ExecutionInvariant.require(ref != null && repository.published(jobId, edge.source(), ref),
                    "Missing committed upstream output");
        }
        repository.startStage(jobId, stageId);
    }

    @Transactional
    void reportProgress(UUID jobId, String stageId, int percent) {
        if (percent < 1 || percent > 99) {
            throw new IllegalArgumentException("Stage progress must be within 1–99");
        }
        repository.reportProgress(jobId, stageId, percent);
    }

    @Transactional
    void completeStage(UUID jobId, String stageId, Map<String, DataReference> outputs,
                       Map<PipelineResult, ArtifactId> results) {
        repository.completeStage(jobId, stageId, outputs);
        if (!results.isEmpty()) {
            repository.completeJob(jobId, results);
        }
    }

    @Transactional(readOnly = true)
    public Optional<ExecutionFailure> failure(UUID jobId) {
        return repository.failure(jobId);
    }

    @Transactional(readOnly = true)
    public Optional<Snapshot> snapshot(UUID jobId) {
        return repository.snapshot(jobId);
    }
}
