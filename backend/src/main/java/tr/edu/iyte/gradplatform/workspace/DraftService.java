package tr.edu.iyte.gradplatform.workspace;

import java.time.Instant;
import java.util.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.annotation.JsonDeserialize;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;
import tr.edu.iyte.gradplatform.workflow.*;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition.RevisionDeserializer;

@Service
public class DraftService {
    private interface StrictFields {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        default void rejectUnknown(String key, Object value) {
            throw new IllegalArgumentException("Unknown draft field");
        }
    }

    public record Input(String stageId, String portName, UUID artifactId) implements StrictFields {}
    public record Position(Double x, Double y) implements StrictFields {}
    public record Restore(@JsonDeserialize(using = RevisionDeserializer.class) long expectedVersion,
                          @JsonDeserialize(using = RevisionDeserializer.class) long revision) implements StrictFields {}
    public record Edit(@JsonDeserialize(using = RevisionDeserializer.class) long expectedVersion,
                       @JsonDeserialize(using = RevisionDeserializer.class) long schemaVersion,
                       PipelineDefinition document, Map<String, Position> layout,
                       List<Input> inputBindings, String providerPreference, Map<String, String> outputLabels) implements StrictFields {}
    public record Draft(UUID projectId, String pipelineId, long draftVersion, int schemaVersion, Long baseRevision,
                        PipelineDefinition document, Map<String, Position> layout, List<Input> inputBindings,
                        String providerPreference, Instant updatedAt, Map<String, String> outputLabels) {}
    record Plan(PipelineDefinition graph, Map<String, ArtifactId> inputs, Optional<PluginId> provider, Map<String, String> labels) {}

    private final DraftRepository drafts;
    private final PipelineRevisionService revisions;

    DraftService(DraftRepository drafts, PipelineRevisionService revisions) {
        this.drafts = drafts;
        this.revisions = revisions;
    }

    public Draft get(UUID id) {
        return drafts.read(id, false);
    }

    private Draft current(UUID id, long version) {
        if (version < 1 || version > 9007199254740991L) throw invalid();
        var draft = drafts.read(id, true);
        if (draft.draftVersion() != version) {
            throw new WorkspaceException("DRAFT_CONFLICT", "Draft changed in another tab. Keep a copy before reloading.");
        }
        if (draft.schemaVersion() != 1) throw invalid();
        return draft;
    }

    private static WorkspaceException invalid() {
        return new WorkspaceException("INVALID_DRAFT", "Check the draft format, positions and input references.");
    }

    private static PipelineDefinition normalize(Draft current, PipelineDefinition graph) {
        return new PipelineDefinition(current.pipelineId(), current.baseRevision() == null ? 1 : current.baseRevision(),
                current.document().name(), graph.parameters(), graph.stages(), graph.edges(), graph.inputs(), graph.results());
    }

    private static Map<String, String> retainedLabels(Draft draft, PipelineDefinition graph) {
        var labels = new HashMap<>(draft.outputLabels());
        labels.keySet().retainAll(graph.results().stream().map(PipelineResult::name).toList());
        return labels;
    }

    @Transactional
    public Draft save(UUID id, Edit edit) {
        var current = current(id, edit.expectedVersion());
        if (edit.schemaVersion() != 1 || edit.document() == null || edit.inputBindings() == null
                || edit.layout() == null) throw invalid();
        var graph = normalize(current, edit.document());
        var ids = new HashSet<String>();
        for (var stage : graph.stages()) {
            if (stage.id().indexOf('\0') >= 0 || stage.id().isBlank() || !ids.add(stage.id())) throw invalid();
        }
        edit.layout().forEach((key, pos) -> {
            if (!ids.contains(key) || pos == null || pos.x() == null || pos.y() == null
                    || !Double.isFinite(pos.x()) || !Double.isFinite(pos.y())) throw invalid();
        });
        var targets = new HashSet<PortReference>();
        for (var input : edit.inputBindings()) {
            if (input == null || !ids.contains(input.stageId()) || input.portName() == null
                    || input.portName().indexOf('\0') >= 0 || input.portName().isBlank() || input.artifactId() == null
                    || !targets.add(new PortReference(input.stageId(), input.portName()))) throw invalid();
        }
        try {
            Optional.ofNullable(edit.providerPreference()).map(PluginId::new);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        if (edit.outputLabels() != null) {
            var names = graph.results().stream().map(r -> r.name()).toList();
            edit.outputLabels().forEach((key, label) -> {
                if (!names.contains(key) || label == null || label.isBlank() || label.length() > 120
                        || label.chars().anyMatch(Character::isISOControl)) throw invalid();
            });
        }
        var labels = edit.outputLabels() == null ? retainedLabels(current, graph) : edit.outputLabels();
        if (labels.equals(current.outputLabels())
                && graph.equals(current.document()) && edit.layout().equals(current.layout())
                && Objects.equals(edit.providerPreference(), current.providerPreference())
                && new HashSet<>(edit.inputBindings()).equals(new HashSet<>(current.inputBindings()))) return current;
        drafts.save(id, edit, graph, labels);
        if (!graph.equals(current.document())) drafts.event(id, "EDITED", "Workflow edited");
        else if (!new HashSet<>(edit.inputBindings()).equals(new HashSet<>(current.inputBindings()))) {
            drafts.event(id, "INPUTS", "Input files changed");
        } else if (!Objects.equals(edit.providerPreference(), current.providerPreference())) {
            drafts.event(id, "ENGINE", "Processing engine changed");
        }
        return get(id);
    }

    @Transactional
    public Draft restore(UUID id, Restore command) {
        var current = current(id, command.expectedVersion());
        if (command.revision() < 1 || command.revision() > 9007199254740991L) throw invalid();
        PipelineDefinition source;
        try {
            source = revisions.load(current.pipelineId(), command.revision());
        } catch (PipelineRevisionService.NotFound missing) {
            throw WorkspaceException.missing();
        }
        // A revision contains no run-specific file or engine. Keep the latest append base.
        long latest = revisions.latestRevision(current.pipelineId());
        var copy = new PipelineDefinition(current.pipelineId(), latest, current.document().name(),
                source.parameters(), source.stages(), source.edges(), source.inputs(), source.results());
        // Explicit restore also repairs projects whose revision history diverged before ownership checks.
        if (!Objects.equals(current.baseRevision(), latest)) drafts.advance(id, copy);
        drafts.save(id, new Edit(current.draftVersion(), 1, copy, Map.of(), List.of(), null, Map.of()), copy, Map.of());
        drafts.event(id, "RESTORED", "Version " + command.revision() + " copied to the draft");
        return get(id);
    }

    Plan inspectPlan(UUID id, long version) {
        var draft = drafts.read(id, false);
        if (version < 1 || version > 9007199254740991L || draft.schemaVersion() != 1) throw invalid();
        if (draft.draftVersion() != version) {
            throw new WorkspaceException("DRAFT_CONFLICT", "Draft changed in another tab. Keep a copy before reloading.");
        }
        var graph = normalize(draft, draft.document());
        return planFrom(draft, graph);
    }

    @Transactional
    Plan prepare(UUID id, long version, boolean needsFloat64) {
        var draft = current(id, version);
        var publication = revisions.publish(normalize(draft, draft.document()), draft.baseRevision(), needsFloat64);
        var graph = publication.definition();
        if (!Objects.equals(draft.baseRevision(), graph.revision())) drafts.advance(id, graph);
        if (publication.precisionUpgrade()) {
            drafts.event(id, "PRECISION_UPGRADED", "Version " + graph.revision() + " uses Float64 for Sentinel-2 NDVI.");
        }
        return planFrom(draft, graph);
    }

    private static Plan planFrom(Draft draft, PipelineDefinition graph) {
        var byTarget = new HashMap<PortReference, ArtifactId>();
        for (var binding : draft.inputBindings()) {
            byTarget.put(new PortReference(binding.stageId(), binding.portName()), new ArtifactId(binding.artifactId()));
        }
        var inputs = new HashMap<String, ArtifactId>();
        for (var input : graph.inputs()) {
            var artifact = byTarget.get(input.target());
            if (artifact != null) inputs.put(input.name(), artifact);
        }
        return new Plan(graph, Map.copyOf(inputs), Optional.ofNullable(draft.providerPreference()).map(PluginId::new), retainedLabels(draft, graph));
    }
}
