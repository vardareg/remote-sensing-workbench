package tr.edu.iyte.gradplatform.api.workspace;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import tr.edu.iyte.gradplatform.workspace.ProjectRunService;
import tr.edu.iyte.gradplatform.workspace.ProjectRunService.*;

@RestController
@RequestMapping("/api/projects/{id}/runs")
record ProjectRunController(ProjectRunService service) {
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    Ticket submit(@PathVariable UUID id, @RequestBody Command command) throws IOException {
        return service.submit(id, command);
    }

    @GetMapping("/by-request/{request}")
    Ticket lookup(@PathVariable UUID id, @PathVariable UUID request) {
        return service.lookup(id, request);
    }

    @GetMapping("/current")
    List<UUID> current(@PathVariable UUID id) {
        return service.current(id);
    }

    @GetMapping("/{job}")
    Detail detail(@PathVariable UUID id, @PathVariable UUID job) throws IOException {
        return service.detail(id, job);
    }
}
