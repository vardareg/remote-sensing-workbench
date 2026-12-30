package tr.edu.iyte.gradplatform.api.workspace;

import java.util.UUID;

import org.springframework.web.bind.annotation.*;
import tr.edu.iyte.gradplatform.workspace.ActivityService;
import tr.edu.iyte.gradplatform.workspace.Page;

@RestController
@RequestMapping("/api/projects/{id}/activity")
record ActivityController(ActivityService activity) {
    @GetMapping
    Page<ActivityService.Entry> list(@PathVariable UUID id, @RequestParam(defaultValue = "all") String kind,
                                     @RequestParam(required = false) String cursor,
                                     @RequestParam(defaultValue = "25") int limit) {
        return activity.list(id, kind, cursor, limit);
    }
}
