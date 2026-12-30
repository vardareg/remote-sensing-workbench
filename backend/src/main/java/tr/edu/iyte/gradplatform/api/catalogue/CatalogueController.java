package tr.edu.iyte.gradplatform.api.catalogue;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import tr.edu.iyte.gradplatform.catalogue.EditorCatalogue;

@RestController
class CatalogueController {
    private final EditorCatalogue catalogue;

    CatalogueController(EditorCatalogue catalogue) {
        this.catalogue = catalogue;
    }

    @GetMapping("/api/catalogue")
    EditorCatalogue.Snapshot catalogue() {
        return catalogue.snapshot();
    }
}
