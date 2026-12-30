package tr.edu.iyte.gradplatform.api.workspace;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import tr.edu.iyte.gradplatform.workspace.LibraryService.Detail;
import tr.edu.iyte.gradplatform.workspace.ProductInspections;

@RestController
@RequestMapping("/api/library")
class ProductController {
    private final ProductInspections products;

    ProductController(ProductInspections products) {
        this.products = products;
    }

    @PostMapping(value = "/products", consumes = {"application/zip", "application/x-tar", "application/octet-stream"})
    ResponseEntity<Detail> upload(@RequestParam UUID requestId, @RequestParam String name,
                                  HttpServletRequest request) throws IOException {
        var detail = products.receive(requestId, name, request.getContentLengthLong(), request.getInputStream());
        return ResponseEntity.accepted().body(detail);
    }

    @GetMapping("/products/requests/{requestId}")
    Detail byRequest(@PathVariable UUID requestId) {
        return products.byRequest(requestId);
    }

    @PostMapping("/{id}/inspection")
    ResponseEntity<Detail> retry(@PathVariable UUID id) {
        return ResponseEntity.accepted().body(products.retry(id));
    }
}
