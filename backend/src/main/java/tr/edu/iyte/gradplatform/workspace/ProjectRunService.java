package tr.edu.iyte.gradplatform.workspace;

import java.io.IOException;
import java.util.*;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.annotation.JsonDeserialize;

import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.execution.*;
import tr.edu.iyte.gradplatform.execution.SubmissionBinder.Binding;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition.RevisionDeserializer;

@Service
public class ProjectRunService {
    public record Command(UUID requestId, @JsonDeserialize(using = RevisionDeserializer.class) Long draftVersion,
                          UUID replayOf) {
        public Command {
            if (requestId == null || (draftVersion == null) == (replayOf == null)
                    || draftVersion != null && (draftVersion < 1 || draftVersion > 9007199254740991L)) {
                throw new IllegalArgumentException("Choose one draft or prior run");
            }
        }
        @JsonAnySetter
        void reject(String key, Object value) {
            throw new IllegalArgumentException("Unknown run field");
        }
    }
    public record Ticket(UUID jobId, String pipelineId, long revision) {}
    public record Detail(UUID jobId, long revision, Map<String, String> inputNames,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, UUID> inputIds,
                         String provider, String providerVersion, List<String> analyses, String replayBlock, Map<String, String> outputLabels) {}

    private final ProjectRunRepository runs;
    private final DraftService drafts;
    private final SubmissionBinder binder;
    private final JobSubmissionService jobs;
    private final ExecutionState state;
    private final ArtifactService artifacts;

    ProjectRunService(ProjectRunRepository runs, DraftService drafts, SubmissionBinder binder,
                      JobSubmissionService jobs, ExecutionState state, ArtifactService artifacts) {
        this.runs = runs;
        this.drafts = drafts;
        this.binder = binder;
        this.jobs = jobs;
        this.state = state;
        this.artifacts = artifacts;
    }

    public ArtifactService.VerifiedRaster openLayer(UUID project, UUID job, UUID layer) throws IOException {
        runs.requireSuccessfulOutput(project, job, layer);
        return artifacts.openNumericGeoTiff(new ArtifactId(layer)).orElseThrow(WorkspaceException::missing);
    }

    public Ticket lookup(UUID project, UUID request) {
        return runs.find(project, request, null).orElseThrow(WorkspaceException::missing);
    }

    public Ticket submit(UUID project, Command command) throws IOException {
        var previous = runs.find(project, command.requestId(), command);
        if (previous.isPresent()) return previous.get();
        try {
            Binding binding;
            Map<String, String> labels;
            if (command.replayOf() != null) {
                binding = replay(original(project, command.replayOf()));
                labels = runs.labels(project, command.replayOf());
            } else {
                // Validate inputs and engine readiness before committing a new pipeline revision.
                var preview = drafts.inspectPlan(project, command.draftVersion());
                var checked = binder.bindDefinition(preview.graph(), preview.inputs(), preview.provider());
                var plan = drafts.prepare(project, command.draftVersion(), checked.needsFloat64());
                labels = plan.labels();
                binding = binder.bind(plan.graph().id(), plan.graph().revision(), plan.inputs(), plan.provider());
            }
            var context = new ExecutionState.ProjectRun(project, command.requestId(), command.draftVersion(), command.replayOf(), labels);
            var job = jobs.submitProject(binding, context);
            return new Ticket(job, binding.definition().id(), binding.definition().revision());
        } catch (DuplicateKeyException | WorkspaceException race) {
            // The state transaction has rolled back. Only the winning writer reaches admission.
            return runs.find(project, command.requestId(), command).orElseThrow(() -> race);
        }
    }

    private Binding original(UUID project, UUID job) {
        runs.requireJob(project, job);
        return state.snapshot(job).orElseThrow(WorkspaceException::missing).binding();
    }

    private Binding replay(Binding old) throws IOException {
        var ids = new HashMap<String, ArtifactId>();
        old.inputs().forEach((name, ref) -> ids.put(name, ref.artifactId()));
        var graph = old.definition();
        Binding next;
        try {
            next = binder.bind(graph.id(), graph.revision(), ids, old.engine().map(ProcessingEngineResolver.Binding::provider));
        } catch (SubmissionRejected failure) {
            var first = failure.issues().getFirst();
            if ("INDEX_MISMATCH".equals(first.code())) throw changed(first.message());
            throw changed("Original input or tool unavailable. " + first.code());
        }
        if (!next.inputs().equals(old.inputs())) throw changed("Input metadata changed.");
        if (!next.stages().equals(old.stages())) throw changed("Tool version or parameters changed.");
        if (!next.engine().map(ProcessingEngineResolver.Binding::configuration)
                .equals(old.engine().map(ProcessingEngineResolver.Binding::configuration))) {
            throw changed("Engine settings changed.");
        }
        return next;
    }

    private static WorkspaceException changed(String reason) {
        return new WorkspaceException("REPLAY_CHANGED", reason + " Review the current draft before starting a new run.");
    }

    public Detail detail(UUID project, UUID job) throws IOException {
        var old = original(project, job);
        String block = null;
        try {
            replay(old);
        } catch (WorkspaceException unavailable) {
            block = unavailable.getMessage();
        }
        var names = new TreeMap<String, String>();
        var ids = new TreeMap<String, UUID>();
        old.inputs().forEach((name, ref) -> {
            names.put(name, ref.metadata().getOrDefault("originalFilename", name));
            if (ref.type() == DataType.UPLOADED_PRODUCT && old.inputs().size() > 1) {
                ids.put(name, ref.artifactId().value());
            }
        });
        return new Detail(job, old.definition().revision(), names, ids,
                old.engine().map(e -> e.provider().value()).orElse(null),
                old.engine().map(e -> e.version().value()).orElse(null),
                old.definition().results().stream().map(r -> r.name()).toList(), block, runs.labels(project, job));
    }

    public List<UUID> current(UUID project) {
        return runs.current(project);
    }
}
