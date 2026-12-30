package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.UUID;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;

@Service
@Lazy(false)
@DependsOnDatabaseInitialization
public class JobSubmissionService {
    private final SubmissionBinder binder;
    private final ExecutionState state;
    private final JobExecutor executor;

    public JobSubmissionService(SubmissionBinder binder, ExecutionState state, JobExecutor executor) {
        this.executor = executor;
        this.binder = binder;
        this.state = state;
    }

    // The single backend owns the in-memory queue. Do not expose submission or
    // finish startup until the previous process's work is durably closed.
    @PostConstruct
    void reconcileStartup() {
        state.reconcileInterruptedJobs();
    }

    // A surrounding transaction would let a worker race an uncommitted job.
    @Transactional(propagation = Propagation.NEVER)
    public UUID submit(String pipelineId, long revision, Map<String, ArtifactId> inputs,
                       Optional<PluginId> provider) throws IOException {
        // Complete artifact I/O and planning before opening the state transaction.
        var binding = binder.bind(pipelineId, revision, inputs, provider);
        return admit(state.create(binding, plan(binding.definition())));
    }

    @Transactional(propagation = Propagation.NEVER)
    public UUID submitProject(SubmissionBinder.Binding binding, ExecutionState.ProjectRun run) {
        return admit(state.create(binding, plan(binding.definition()), run));
    }

    private UUID admit(UUID jobId) {
        try {
            executor.admit(jobId);
        } catch (RuntimeException failure) {
            // Never overwrite a job already claimed by another runner.
            if (state.failAdmission(jobId)) {
                throw new AdmissionFailed(jobId, failure);
            }
        }
        return jobId;
    }

    static List<String> plan(PipelineDefinition graph) {
        var incoming = new HashMap<String, Integer>();
        var outgoing = new HashMap<String, List<String>>();
        graph.stages().forEach(stage -> incoming.put(stage.id(), 0));
        for (var edge : graph.edges()) {
            var target = edge.target().stageId();
            incoming.merge(target, 1, Integer::sum);
            outgoing.computeIfAbsent(edge.source().stageId(), key -> new ArrayList<>()).add(target);
        }

        // Newly eligible stages compete with every other ready stage by ID.
        var ready = new PriorityQueue<String>();
        incoming.forEach((id, count) -> {
            if (count == 0) {
                ready.add(id);
            }
        });
        var order = new ArrayList<String>();
        while (!ready.isEmpty()) {
            var id = ready.remove();
            order.add(id);
            for (var target : outgoing.getOrDefault(id, List.of())) {
                if (incoming.merge(target, -1, Integer::sum) == 0) {
                    ready.add(target);
                }
            }
        }
        if (order.size() != graph.stages().size()) {
            throw new IllegalStateException("Validated graph has no complete execution plan");
        }
        return List.copyOf(order);
    }
}
