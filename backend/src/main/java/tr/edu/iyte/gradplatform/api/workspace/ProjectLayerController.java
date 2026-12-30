package tr.edu.iyte.gradplatform.api.workspace;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.DisconnectedClientHelper;

import tr.edu.iyte.gradplatform.api.artifact.ArtifactAccessAdvice;
import tr.edu.iyte.gradplatform.artifact.ArtifactAccessException;
import tr.edu.iyte.gradplatform.workspace.ProjectRunService;

@RestController
@RequestMapping("/api/projects/{id}/runs/{job}/layers/{layer}")
record ProjectLayerController(ProjectRunService runs) {
    @GetMapping("/geotiff")
    void download(@PathVariable UUID id, @PathVariable UUID job, @PathVariable UUID layer,
                  HttpServletResponse response) throws IOException {
        // Verify before sending headers. Copy from the same open handle, without a path lookup.
        try (var raster = runs.openLayer(id, job, layer)) {
            var dates = raster.raster().dates();
            String suffix = dates == null ? "" : "-" + dates.before() + "-" + dates.after() + "-"
                    + (dates.role().equals("difference") ? dates.order().replace(" - ", "-minus-") : dates.role());
            var name = raster.raster().bandNames().getFirst() + suffix + "-" + id + "-" + job + "-" + layer + ".tif";
            response.setContentType("image/tiff");
            response.setContentLengthLong(raster.reference().sizeBytes());
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString());
            response.setHeader("X-Content-Type-Options", "nosniff");
            raster.stream().transferTo(response.getOutputStream());
        } catch (IOException failure) {
            // Never append a problem document to a partially transferred TIFF.
            if (response.isCommitted() || DisconnectedClientHelper.isClientDisconnectedException(failure)) return;
            response.reset();
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            throw failure;
        }
    }

    @ExceptionHandler(ArtifactAccessException.class)
    ProblemDetail accessFailure(ArtifactAccessException failure) {
        return ArtifactAccessAdvice.toProblem(failure);
    }
}
