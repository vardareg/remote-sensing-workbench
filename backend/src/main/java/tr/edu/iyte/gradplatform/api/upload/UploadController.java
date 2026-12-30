package tr.edu.iyte.gradplatform.api.upload;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import tr.edu.iyte.gradplatform.artifact.ArtifactService;

import tr.edu.iyte.gradplatform.model.DataType;

@RestController
class UploadController {
    private final ArtifactService artifacts;

    UploadController(ArtifactService artifacts) {
        this.artifacts = artifacts;
    }

    record UploadResponse(UUID artifactId, DataType type) {}

    @PostMapping(path = "/api/uploads", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    UploadResponse upload(@RequestPart("file") MultipartFile file) throws IOException {
        if (file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Empty upload");
        }
        String name = file.getOriginalFilename();
        Map<String, String> metadata = name == null ? Map.of() : Map.of("originalFilename", name);
        try (var input = file.getInputStream()) {
            var ref = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff", metadata, null, input::transferTo);
            return new UploadResponse(ref.artifactId().value(), ref.type());
        }
    }
}
