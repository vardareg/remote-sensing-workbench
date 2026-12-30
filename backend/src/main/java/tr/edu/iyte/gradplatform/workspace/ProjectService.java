package tr.edu.iyte.gradplatform.workspace;

import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.annotation.JsonDeserialize;

import tr.edu.iyte.gradplatform.artifact.ArtifactFileCleanup;
import tr.edu.iyte.gradplatform.artifact.ProductRegion;
import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.catalogue.EditorCatalogue;
import tr.edu.iyte.gradplatform.plugin.contract.PluginCategory;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;
import tr.edu.iyte.gradplatform.workflow.StageReference;
import tr.edu.iyte.gradplatform.workflow.WorkflowValidator;

@Service
public class ProjectService {
    public record Selection(String pluginId, String operationId, Map<String, Object> settings,
                            String inputOperation, String inputPort) {
        String key() { return pluginId + "/" + operationId; }
    }
    public record DatedInput(String role, UUID itemId) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Create(String displayName, UUID itemId, List<String> analyses, UUID clientRequestId,
                         String workflowMode, List<Selection> selections, ProductRegion region, List<DatedInput> inputs) {
        public Create(String displayName, UUID itemId, List<String> analyses, UUID clientRequestId,
                      String workflowMode, List<Selection> selections, ProductRegion region) {
            this(displayName, itemId, analyses, clientRequestId, workflowMode, selections, region, null);
        }

        public Create(String displayName, UUID itemId, List<String> analyses, UUID clientRequestId,
                      String workflowMode, List<Selection> selections) {
            this(displayName, itemId, analyses, clientRequestId, workflowMode, selections, null);
        }

        public Create(String displayName, UUID itemId, List<String> analyses, UUID clientRequestId) {
            this(displayName, itemId, analyses, clientRequestId, null, null);
        }
    }
    public record Rename(String displayName,
                         @JsonDeserialize(using = PipelineDefinition.RevisionDeserializer.class) long expectedVersion) {}
    public record Summary(UUID projectId, String pipelineId, String displayName, long projectVersion,
                          Instant createdAt, Instant updatedAt, UUID lastSuccessfulJobId, long activeJobs, String workflowMode) {}
    public record Card(@JsonUnwrapped Summary project, String firstSource, int sourceCount, List<String> analyses, UUID firstItemId) {
        static Card from(Summary project, String firstSource, int count, UUID itemId, PipelineDefinition document) {
            var labels = new LinkedHashSet<String>();
            for (var stage : document.stages()) {
                if (stage.category() != PluginCategory.ANALYSIS_TOOL) continue;
                var operation = stage.parameters().get("operation");
                if (stage.reference() instanceof StageReference.Plugin plugin
                        && plugin.id().value().equals("band-math")
                        && operation instanceof String && List.of("NDVI", "NDWI", "NDMI", "NBR").contains(operation)) {
                    labels.add(operation.toString());
                } else if (stage.reference() instanceof StageReference.Plugin tool
                        && tool.id().value().equals("index-change")) {
                    labels.add("Two-date change");
                } else if (stage.reference() instanceof StageReference.Plugin tool
                        && tool.id().value().equals("threshold-area")) {
                    labels.add("Threshold area");
                } else {
                    labels.add("Custom workflow");
                }
            }
            if (labels.isEmpty()) labels.add("Custom workflow");
            return new Card(project, firstSource, count, List.copyOf(labels), itemId);
        }
    }
    public record Draft(long draftVersion, int schemaVersion, Long baseRevision, PipelineDefinition document,
                        UUID uploadId) {}
    public record Project(Summary project, Draft draft) {}
    public record Creation(boolean created, Project value) {}

    private final EditorCatalogue catalogue;
    private final ProjectRepository projects;
    private final LibraryService library;
    private final WorkflowValidator validator;
    private final TransactionTemplate transaction;

    private final ArtifactFileCleanup files;

    public ProjectService(ProjectRepository projects, LibraryService library, WorkflowValidator validator,
                          TransactionTemplate transaction, EditorCatalogue catalogue, ArtifactFileCleanup files) {
        this.files = files;
        this.catalogue = catalogue;
        this.projects = projects;
        this.library = library;
        this.validator = validator;
        this.transaction = transaction;
    }

    public Page<Card> list(String q, String cursor, int limit) {
        return projects.list(q.strip(), Page.Cursor.parse(cursor, limit), limit);
    }

    public Project get(UUID id) {
        return new Project(projects.get(id), projects.draft(id));
    }

    private static String name(String value) {
        if (value == null || value.isBlank() || value.strip().length() > 120
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new WorkspaceException("INVALID_NAME", "Enter a project name of 1 to 120 characters.");
        }
        return value.strip();
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void delete(UUID id) {
        transaction.executeWithoutResult(status -> projects.delete(id));
        try {
            files.finish(id);
        } catch (UncheckedIOException failure) {
            throw new WorkspaceException("STORAGE_UNAVAILABLE",
                    "Project removed. File cleanup is pending. Check disk permissions and retry deletion or restart the server.");
        }
    }

    @Transactional
    public Summary rename(UUID id, Rename request) {
        projects.rename(id, name(request.displayName()), request.expectedVersion());
        return projects.get(id);
    }

    public Creation create(Create request) {
        var analyses = request.analyses();
        boolean modern = request.workflowMode() != null || request.selections() != null;
        boolean advanced = "ADVANCED".equals(request.workflowMode());
        var selections = request.selections();
        boolean pair = request.inputs() != null;
        if (pair && (!modern || request.region() == null || request.inputs().size() != 2
                || request.inputs().stream().anyMatch(i -> i == null || i.itemId() == null || i.role() == null)
                || !request.inputs().stream().map(DatedInput::role).toList().containsAll(List.of("before", "after")))) {
            throw new WorkspaceException("INVALID_PROJECT", "Choose a before and an after product and a shared area.");
        }
        if (pair == (request.itemId() != null) || request.clientRequestId() == null || (modern
                ? analyses != null || (!advanced && !"BASIC".equals(request.workflowMode()))
                    || selections == null || advanced != selections.isEmpty() || selections.stream().anyMatch(java.util.Objects::isNull)
                    || selections.stream().map(Selection::key).distinct().count() != selections.size()
                : analyses == null || analyses.isEmpty() || analyses.size() > 2
                    || analyses.stream().anyMatch(java.util.Objects::isNull)
                    || analyses.stream().distinct().count() != analyses.size())) {
            throw new WorkspaceException("INVALID_PROJECT", "Choose a valid workflow mode and distinct operations.");
        }
        boolean explore = !modern && analyses.contains(InitialDraft.EXPLORE);
        if (explore && analyses.size() != 1) {
            throw new WorkspaceException("INVALID_PROJECT", "Choose Explore image separately from index calculations.");
        }
        var command = new Create(name(request.displayName()), request.itemId(),
                modern ? null : analyses.stream().sorted().toList(), request.clientRequestId(), request.workflowMode(), selections, request.region(), request.inputs());
        var previous = projects.replay(command);
        if (previous.isPresent()) return new Creation(false, get(previous.get()));

        // Verify the immutable input before opening the write transaction.
        var image = library.detail(pair ? command.inputs().getFirst().itemId() : command.itemId());
        var later = pair ? library.detail(command.inputs().getLast().itemId()) : null;
        if (pair) {
            if (image.product() == null || later.product() == null
                    || later.item().inspectionState() != LibraryService.State.READY
                    || image.item().inspectionState() != LibraryService.State.READY) {
                throw new WorkspaceException("INCOMPATIBLE_IMAGE", "Select two ready Level-2 products.");
            }
            try {
                AcquisitionPair.validate(image.product(), later.product());
            } catch (IllegalArgumentException invalid) {
                throw new WorkspaceException("INCOMPATIBLE_IMAGE", invalid.getMessage());
            }
            if (image.product().acquiredAt().isAfter(later.product().acquiredAt())) {
                var swap = later;
                later = image;
                image = swap;
            }
        }
        if (image.item().inspectionState() != LibraryService.State.READY
                || image.item().product() != (request.region() != null)
                || (image.item().product() && (!modern || image.product() == null))
                || (!modern && !explore && !image.analyses().containsAll(analyses))) {
            throw new WorkspaceException("INCOMPATIBLE_IMAGE", "Choose analyses supported by the image bands.");
        }
        var snapshot = catalogue.snapshot();
        var suggested = snapshot.providers().stream()
                .filter(p -> p.ready() && p.supportedUploads().contains(DataType.UPLOADED_PRODUCT)
                        && p.recommendations().contains(DataType.UPLOADED_PRODUCT))
                .map(EditorCatalogue.Provider::id).toList();
        // Never resolve competing recommendations by catalogue order.
        var preference = command.region() != null && !advanced && suggested.size() == 1 ? suggested.getFirst() : null;
        var id = UUID.randomUUID();
        var document = pair ? InitialDraft.paired("p-" + id, command, image, later, snapshot)
                : modern ? InitialDraft.selected("p-" + id, command, image, snapshot)
                : InitialDraft.build("p-" + id, command.displayName(), command.analyses());
        var issues = validator.validate(document);
        for (var issue : issues) {
            if (issue.code().equals("INVALID_PARAMETER")) {
                throw new WorkspaceException("INVALID_SELECTION", issue.location() + " — " + issue.message());
            }
        }
        boolean unavailable = document.stages().stream().anyMatch(stage ->
                stage.reference() instanceof StageReference.Plugin plugin &&
                        (stage.category() == PluginCategory.DATA_INGESTOR
                                ? snapshot.unavailableReaders().containsKey(plugin.id().value())
                                : !catalogue.available(plugin.id())));
        if (unavailable || issues.stream().anyMatch(issue -> !advanced || !issue.code().equals("NO_RESULTS"))) {
            throw new WorkspaceException("UNAVAILABLE_WORKFLOW", "Required workflow tools are unavailable.");
        }
        var bindings = new java.util.HashMap<String, UUID>();
        for (var input : document.inputs()) {
            var detail = pair && input.name().startsWith("after") ? later : image;
            bindings.put(input.name(), detail.item().uploadId());
        }
        var sources = pair ? List.of(image.item(), later.item()) : List.of(image.item());
        return transaction.execute(status -> {
            projects.lockSources(sources);
            boolean created = projects.insert(id, command, document, bindings, preference);
            return new Creation(created, get(created ? id : projects.replay(command).orElseThrow()));
        });
    }
}
