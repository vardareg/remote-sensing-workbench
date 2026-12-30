package tr.edu.iyte.gradplatform.api.workspace;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.WebRequest;

import tr.edu.iyte.gradplatform.workspace.LibraryService;
import tr.edu.iyte.gradplatform.workspace.Page;
import tr.edu.iyte.gradplatform.workspace.UploadRemoval;

@RestController
@RequestMapping("/api/library")
class LibraryController {
    private final LibraryService service;

    private final UploadRemoval removal;

    LibraryController(LibraryService service, UploadRemoval removal) {
        this.removal = removal;
        this.service = service;
    }

    record Register(UUID uploadId) {}

    @PostMapping
    ResponseEntity<LibraryService.Detail> register(@RequestBody Register request) {
        var result = service.register(request.uploadId());
        return ResponseEntity.status(result.created() ? 201 : 200).body(result.detail());
    }

    @GetMapping
    Page<LibraryService.Item> list(@RequestParam(defaultValue = "") String q,
                                   @RequestParam(defaultValue = "") String band,
                                   @RequestParam(required = false) Instant from,
                                   @RequestParam(required = false) Instant to,
                                   @RequestParam(required = false) String cursor,
                                   @RequestParam(defaultValue = "20") int limit) {
        return service.list(q, band, from, to, cursor, limit);
    }

    @GetMapping("/by-upload/{upload}")
    LibraryService.Detail byUpload(@PathVariable UUID upload) {
        return service.byUpload(upload);
    }

    @DeleteMapping("/{id}")
    Removed delete(@PathVariable UUID id) {
        removal.delete(id);
        return new Removed(id);
    }

    record Removed(UUID itemId) {}

    @GetMapping("/{id}")
    LibraryService.Detail get(@PathVariable UUID id) {
        return service.detail(id);
    }

    @GetMapping("/{id}/preview")
    ResponseEntity<byte[]> preview(@PathVariable UUID id,
                                   @RequestParam(required = false) String band,
                                   @RequestParam(required = false) String r,
                                   @RequestParam(required = false) String g,
                                   @RequestParam(required = false) String b,
                                   @RequestParam(defaultValue = "band") String stretch,
                                   @RequestParam(defaultValue = "false") boolean thumbnail,
                                   WebRequest request) {
        var rendered = service.previewWithDigest(id, band, r, g, b, stretch, thumbnail);
        String etag = etagFor(rendered.digest(), "library-preview-v2:" + rendered.variant());
        var cacheControl = CacheControl.noCache().cachePrivate().mustRevalidate();
        if (request.checkNotModified(etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).cacheControl(cacheControl).eTag(etag).build();
        }
        return ResponseEntity.ok()
                .cacheControl(cacheControl)
                .eTag(etag)
                .contentType(MediaType.IMAGE_PNG)
                .body(rendered.png());
    }

    private static String etagFor(String digest, String variant) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            md.update(digest.getBytes(StandardCharsets.UTF_8));
            md.update((byte) ':');
            md.update(variant.getBytes(StandardCharsets.UTF_8));
            return "\"" + HexFormat.of().formatHex(md.digest(), 0, 16) + "\"";
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
