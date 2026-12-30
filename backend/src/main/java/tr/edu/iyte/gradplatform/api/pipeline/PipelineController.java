package tr.edu.iyte.gradplatform.api.pipeline;

import java.net.URI;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;
import tr.edu.iyte.gradplatform.workflow.PipelineRevisionService;
import tr.edu.iyte.gradplatform.workflow.WorkflowValidator;
import tr.edu.iyte.gradplatform.workflow.WorkflowValidator.Issue;

@RestController
@RequestMapping("/api/pipelines")
class PipelineController {
    private final WorkflowValidator validator;
    private final PipelineRevisionService revisions;

    PipelineController(WorkflowValidator validator, PipelineRevisionService revisions) {
        this.revisions = revisions;
        this.validator = validator;
    }

    record ValidationReport(boolean valid, List<Issue> issues) {
        ValidationReport(List<Issue> issues) {
            this(issues.isEmpty(), List.copyOf(issues));
        }
    }

    @PostMapping(path = "/validate", consumes = MediaType.APPLICATION_JSON_VALUE)
    ValidationReport validate(@RequestBody PipelineDefinition definition) {
        return new ValidationReport(validator.validate(definition));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<PipelineDefinition> create(@RequestBody PipelineDefinition definition) {
        return created(revisions.create(definition));
    }

    @PostMapping(path = "/{id}/revisions", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<PipelineDefinition> append(@PathVariable String id, @RequestBody PipelineDefinition edit) {
        return created(revisions.append(id, edit));
    }

    @GetMapping("/{id}/revisions/{revision}")
    PipelineDefinition load(@PathVariable String id, @PathVariable long revision) {
        return revisions.load(id, revision);
    }

    private ResponseEntity<PipelineDefinition> created(PipelineDefinition saved) {
        var location = URI.create("/api/pipelines/" + saved.id() + "/revisions/" + saved.revision());
        return ResponseEntity.created(location).body(saved);
    }

    @ExceptionHandler(PipelineRevisionService.InvalidDefinition.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_CONTENT)
    ValidationReport invalidDefinition(PipelineRevisionService.InvalidDefinition failure) {
        return new ValidationReport(failure.issues());
    }

    @ExceptionHandler(PipelineRevisionService.ProjectOwned.class)
    ProblemDetail projectOwned() {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "Open the project to edit this workflow or change the pipeline ID to save a separate copy.");
        problem.setProperty("code", "PROJECT_OWNED");
        return problem;
    }

    @ExceptionHandler(PipelineRevisionService.Conflict.class)
    ProblemDetail conflict() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "Pipeline already exists or the submitted revision is no longer current");
    }

    @ExceptionHandler(PipelineRevisionService.NotFound.class)
    ProblemDetail notFound() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Pipeline or revision not found");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ValidationReport malformedDefinition() {
        return new ValidationReport(List.of(new Issue("MALFORMED_DEFINITION", "body",
                "Expected a JSON pipeline definition with supported fields and value types")));
    }
}
