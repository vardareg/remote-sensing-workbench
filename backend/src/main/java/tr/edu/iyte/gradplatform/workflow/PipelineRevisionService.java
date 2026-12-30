package tr.edu.iyte.gradplatform.workflow;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tr.edu.iyte.gradplatform.plugin.contract.CalculationPolicy;
import tr.edu.iyte.gradplatform.workflow.WorkflowValidator.Issue;

@Service
public class PipelineRevisionService {
    private final WorkflowValidator validator;
    private final PipelineRevisionRepository repository;

    PipelineRevisionService(WorkflowValidator validator, PipelineRevisionRepository repository) {
        this.validator = validator;
        this.repository = repository;
    }

    @Transactional
    public PipelineDefinition create(PipelineDefinition definition) {
        if (repository.projectOwns(definition.id())) throw new ProjectOwned();
        return createRevision(definition);
    }

    private PipelineDefinition createRevision(PipelineDefinition definition) {
        if (definition.revision() != 1) {
            throw new InvalidDefinition(List.of(new Issue("INVALID_REVISION", "revision",
                    "A new pipeline must start at revision 1")));
        }
        return save(definition);
    }

    /** The submitted revision identifies the base the editor loaded. */
    @Transactional
    public PipelineDefinition append(String id, PipelineDefinition edit) {
        if (repository.projectOwns(id)) throw new ProjectOwned();
        return appendRevision(id, edit);
    }

    private PipelineDefinition appendRevision(String id, PipelineDefinition edit) {
        if (!id.equals(edit.id())) {
            throw new InvalidDefinition(List.of(new Issue("PIPELINE_ID_MISMATCH", "id",
                    "The definition ID must match the requested pipeline")));
        }
        long base = edit.revision();
        if (base < 1 || base == Long.MAX_VALUE) {
            throw new InvalidDefinition(List.of(new Issue("INVALID_REVISION", "revision",
                    "Expected a positive base revision with room for a successor")));
        }
        long latest = repository.latestRevision(id);
        if (latest == 0) {
            throw new NotFound();
        }
        if (latest != base) {
            throw new Conflict();
        }
        return save(new PipelineDefinition(id, base + 1, edit.name(), edit.parameters(), edit.stages(),
                edit.edges(), edit.inputs(), edit.results()));
    }

    public record Revision(PipelineDefinition definition, CalculationPolicy policy) {}
    public record Publication(PipelineDefinition definition, boolean precisionUpgrade) {}

    /** The draft row is locked. A concurrent submitter may already have advanced the base revision. */
    @Transactional
    public Publication publish(PipelineDefinition graph, Long base, boolean needsFloat64) {
        if (base == null) return new Publication(createRevision(graph), false);
        if (repository.latestRevision(graph.id()) != base) throw new Conflict();
        var existing = revision(graph.id(), base);
        var previous = existing.definition();
        boolean upgrade = needsFloat64 && existing.policy() == CalculationPolicy.LEGACY;
        if (previous.parameters().equals(graph.parameters())
                && previous.stages().equals(graph.stages()) && previous.edges().equals(graph.edges())
                && previous.inputs().stream().sorted(java.util.Comparator.comparing(PipelineInput::name)).toList()
                    .equals(graph.inputs().stream().sorted(java.util.Comparator.comparing(PipelineInput::name)).toList())
                && previous.results().stream().sorted(java.util.Comparator.comparing(PipelineResult::name)).toList()
                    .equals(graph.results().stream().sorted(java.util.Comparator.comparing(PipelineResult::name)).toList())) {
            if (!upgrade) return new Publication(previous, false);
        }
        return new Publication(appendRevision(graph.id(), graph), upgrade);
    }

    private PipelineDefinition save(PipelineDefinition definition) {
        var issues = validator.validate(definition);
        if (!issues.isEmpty()) {
            throw new InvalidDefinition(issues);
        }
        if (!repository.insert(definition)) {
            throw new Conflict();
        }
        return definition;
    }

    @Transactional(readOnly = true)
    public PipelineDefinition load(String id, long revision) {
        return revision(id, revision).definition();
    }

    @Transactional(readOnly = true)
    public Revision revision(String id, long revision) {
        return repository.find(id, revision).orElseThrow(NotFound::new);
    }

    public static final class InvalidDefinition extends RuntimeException {
        private final List<Issue> issues;

        InvalidDefinition(List<Issue> issues) {
            this.issues = List.copyOf(issues);
        }

        public List<Issue> issues() {
            return issues;
        }
    }

    public long latestRevision(String id) {
        return repository.latestRevision(id);
    }

    public static final class ProjectOwned extends RuntimeException {}
    public static final class Conflict extends RuntimeException {}
    public static final class NotFound extends RuntimeException {}
}
