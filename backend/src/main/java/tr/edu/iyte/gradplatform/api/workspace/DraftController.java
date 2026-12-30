package tr.edu.iyte.gradplatform.api.workspace;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import tr.edu.iyte.gradplatform.workspace.DraftService;

@RestController
@RequestMapping("/api/projects/{id}/draft")
record DraftController(DraftService drafts) {
    @GetMapping
    DraftService.Draft read(@PathVariable UUID id) {
        return drafts.get(id);
    }

    @PostMapping("/restore")
    DraftService.Draft restore(@PathVariable UUID id, @RequestBody DraftService.Restore command) {
        return drafts.restore(id, command);
    }

    @PutMapping
    DraftService.Draft save(@PathVariable UUID id, @RequestBody DraftService.Edit edit) {
        return drafts.save(id, edit);
    }
}
