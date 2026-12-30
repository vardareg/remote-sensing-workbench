package tr.edu.iyte.gradplatform.api.workspace;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import tr.edu.iyte.gradplatform.workspace.Page;
import tr.edu.iyte.gradplatform.workspace.ProjectService;

@RestController
@RequestMapping("/api/projects")
class ProjectController {
    private final ProjectService service;

    ProjectController(ProjectService service) {
        this.service = service;
    }

    @GetMapping
    Page<ProjectService.Card> list(@RequestParam(defaultValue = "") String q,
                                      @RequestParam(required = false) String cursor,
                                      @RequestParam(defaultValue = "20") int limit) {
        return service.list(q, cursor, limit);
    }

    @PostMapping
    ResponseEntity<ProjectService.Project> create(@RequestBody ProjectService.Create request) {
        var result = service.create(request);
        return ResponseEntity.status(result.created() ? 201 : 200).body(result.value());
    }

    @GetMapping("/{id}")
    ProjectService.Project get(@PathVariable UUID id) {
        return service.get(id);
    }

    record Removed(UUID projectId) {}

    @DeleteMapping("/{id}")
    Removed delete(@PathVariable UUID id) {
        service.delete(id);
        return new Removed(id);
    }

    @PatchMapping("/{id}")
    ProjectService.Summary rename(@PathVariable UUID id, @RequestBody ProjectService.Rename request) {
        return service.rename(id, request);
    }
}
