package tr.edu.iyte.gradplatform.api.artifact;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.NoSuchElementException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.util.DisconnectedClientHelper;

import tr.edu.iyte.gradplatform.artifact.ArtifactAccessException;
import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.artifact.PreviewParams;
import tr.edu.iyte.gradplatform.artifact.QualityMask;
import tr.edu.iyte.gradplatform.artifact.RasterCoordinates;
import tr.edu.iyte.gradplatform.artifact.RasterValueService;
import tr.edu.iyte.gradplatform.artifact.RasterWindow;
import tr.edu.iyte.gradplatform.artifact.ResultService;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;

@RestController
@RequestMapping("/api/artifacts/{id}")
class ArtifactController {
    private static final CacheControl REVALIDATE_PRIVATE = CacheControl.noCache().cachePrivate().mustRevalidate();

    private final ArtifactService artifacts;
    private final ResultService results;
    private final RasterValueService values;

    ArtifactController(ArtifactService artifacts, ResultService results, RasterValueService values) {
        this.values = values;
        this.artifacts = artifacts;
        this.results = results;
    }

    record MetadataResponse(UUID artifactId, DataType type, String mediaType, long sizeBytes,
                            String digestAlgorithm, String digest, RasterMetadata raster, String previewUrl,
                            String profileUrl, String bundleUrl,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                            String thresholdReportUrl,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                            boolean numericGeoTiff,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                            Long jointValid,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                            java.util.Map<String, QualityMask.Summary> quality) {}

    record BundleResponse(MetadataResponse ndvi, MetadataResponse ndwi, MetadataResponse profile) {}

    @GetMapping
    MetadataResponse metadata(@PathVariable UUID id) throws IOException {
        return response(artifacts.metadata(new ArtifactId(id)));
    }

    private MetadataResponse response(ArtifactService.Metadata metadata) {
        var ref = metadata.reference();
        var id = ref.artifactId().value();
        var base = "/api/artifacts/" + id;
        return new MetadataResponse(id, ref.type(), ref.mediaType(), ref.sizeBytes(),
                ref.digestAlgorithm(), ref.digest(), metadata.raster(),
                metadata.hasPreview() ? base + "/preview" : null,
                ref.type() == DataType.SPECTRAL_PROFILE ? base + "/profile" : null,
                ref.type() == DataType.RESULT_BUNDLE ? base + "/bundle" : null,
                ref.type() == DataType.THRESHOLD_REPORT ? base + "/threshold-report" : null,
                metadata.numericGeoTiff(),
                ref.metadata().containsKey("jointValid") ? Long.valueOf(ref.metadata().get("jointValid")) : null,
                ref.type() == DataType.SOURCE_RASTER ? QualityMask.summaries(ref) : java.util.Map.of());
    }

    @GetMapping("/location")
    RasterCoordinates.Location location(@PathVariable UUID id, @RequestParam int column,
                                          @RequestParam int row) throws IOException {
        try {
            return values.location(new ArtifactId(id), column, row);
        } catch (IllegalArgumentException outside) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_COORDINATE", "Invalid raster cell");
        }
    }

    @GetMapping("/pixel")
    RasterValueService.Pixel pixel(@PathVariable UUID id, @RequestParam double longitude,
                                    @RequestParam double latitude) throws IOException {
        try {
            return values.pixel(new ArtifactId(id), longitude, latitude);
        } catch (IllegalArgumentException outside) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_COORDINATE", "Invalid raster coordinate");
        }
    }

    @GetMapping("/statistics")
    RasterValueService.Statistics statistics(@PathVariable UUID id) throws IOException {
        return values.statistics(new ArtifactId(id));
    }

    private static RasterWindow window(Integer column, Integer row, Integer width, Integer height) {
        if (column == null && row == null && width == null && height == null) return null;
        if (column == null || row == null || width == null || height == null) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_WINDOW",
                    "Specify column, row, width and height in native cells.");
        }
        return new RasterWindow(column, row, width, height);
    }

    @GetMapping("/quality/pixel")
    QualityMask.Pixel qualityPixel(@PathVariable UUID id, @RequestParam String index,
                                    @RequestParam int column, @RequestParam int row) throws IOException {
        try {
            return artifacts.qualityPixel(new ArtifactId(id), index, column, row);
        } catch (IllegalArgumentException invalid) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_QUALITY", invalid.getMessage());
        }
    }

    @GetMapping(value = "/quality/preview", produces = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> qualityPreview(@PathVariable UUID id, @RequestParam String index,
            @RequestParam(required = false) Integer column, @RequestParam(required = false) Integer row,
            @RequestParam(required = false) Integer width, @RequestParam(required = false) Integer height) throws IOException {
        try {
            var bytes = artifacts.qualityPreview(new ArtifactId(id), index, window(column, row, width, height));
            return ResponseEntity.ok().cacheControl(REVALIDATE_PRIVATE).body(bytes);
        } catch (RasterWindow.InvalidWindow invalid) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_WINDOW", invalid.getMessage());
        } catch (IllegalArgumentException invalid) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_QUALITY", invalid.getMessage());
        }
    }

    @GetMapping("/values")
    ResponseEntity<RasterValueService.GridValues> values(
            @PathVariable UUID id, @RequestParam(required = false) Integer column,
            @RequestParam(required = false) Integer row, @RequestParam(required = false) Integer width,
            @RequestParam(required = false) Integer height, WebRequest request) throws IOException {
        var window = window(column, row, width, height);
        try {
            var response = values.valuesWithDigest(new ArtifactId(id), window);
            String etag = etagFor(response.digest(), window == null ? "values-v1" : "window-v1:" + window);
            if (request.checkNotModified(etag)) {
                return ResponseEntity.status(HttpStatus.NOT_MODIFIED).cacheControl(REVALIDATE_PRIVATE).eTag(etag).build();
            }
            return ResponseEntity.ok().cacheControl(REVALIDATE_PRIVATE).eTag(etag).body(response.body());
        } catch (RasterWindow.InvalidWindow invalid) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_WINDOW", invalid.getMessage());
        } catch (RasterValueService.GridTooLargeException oversized) {
            throw new GridTooLargeApiException(oversized.getMessage());
        }
    }

    @GetMapping("/preview")
    ResponseEntity<byte[]> preview(@PathVariable UUID id,
                                   @RequestParam(required = false) Integer column,
                                   @RequestParam(required = false) Integer row,
                                   @RequestParam(required = false) Integer width,
                                   @RequestParam(required = false) Integer height,
                                   @RequestParam(required = false) String band,
                                   @RequestParam(required = false) String r,
                                   @RequestParam(required = false) String g,
                                   @RequestParam(required = false) String b,
                                   @RequestParam(defaultValue = "band") String stretch,
                                   WebRequest request) throws IOException {
        var artifactId = new ArtifactId(id);
        var params = PreviewParams.parse(band, r, g, b, stretch);
        try {
            var window = window(column, row, width, height);
            var rendered = params.hasCustomSelection() || window != null
                    ? artifacts.previewRendered(artifactId, params, window)
                    : artifacts.previewWithDigest(artifactId);
            String variant = params.hasCustomSelection()
                    ? String.join("|", String.valueOf(params.band()), String.valueOf(params.r()),
                    String.valueOf(params.g()), String.valueOf(params.b()), String.valueOf(params.sharedStretch()))
                    : "default";
            if (window != null) variant += ":" + window;
            String etag = etagFor(rendered.digest(), "preview-v2:" + variant);
            if (request.checkNotModified(etag)) {
                return ResponseEntity.status(HttpStatus.NOT_MODIFIED).cacheControl(REVALIDATE_PRIVATE).eTag(etag).build();
            }
            return ResponseEntity.ok()
                    .cacheControl(REVALIDATE_PRIVATE)
                    .eTag(etag)
                    .contentType(MediaType.IMAGE_PNG)
                    .body(rendered.png());
        } catch (RasterWindow.InvalidWindow invalid) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_WINDOW", invalid.getMessage());
        } catch (IllegalArgumentException invalid) {
            throw new PreviewParams.InvalidPreviewParamException("INVALID_BAND", invalid.getMessage());
        }
    }

    @GetMapping("/bundle")
    BundleResponse bundle(@PathVariable UUID id) throws IOException {
        var bundle = results.bundle(new ArtifactId(id));
        return new BundleResponse(response(bundle.ndvi()), response(bundle.ndwi()), response(bundle.profile()));
    }

    @GetMapping(value = "/threshold-report", produces = MediaType.APPLICATION_JSON_VALUE)
    byte[] thresholdReport(@PathVariable UUID id) throws IOException {
        return results.thresholdReport(new ArtifactId(id));
    }

    @GetMapping(value = "/profile", produces = MediaType.APPLICATION_JSON_VALUE)
    byte[] profile(@PathVariable UUID id) throws IOException {
        return results.profile(new ArtifactId(id));
    }

    private static final class GridTooLargeApiException extends RuntimeException {
        GridTooLargeApiException(String message) {
            super(message);
        }
    }

    @ExceptionHandler(GridTooLargeApiException.class)
    ProblemDetail gridTooLarge(GridTooLargeApiException failure) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, failure.getMessage());
        problem.setProperty("code", "GRID_TOO_LARGE");
        return problem;
    }

    @ExceptionHandler(PreviewParams.InvalidPreviewParamException.class)
    ProblemDetail invalidParam(PreviewParams.InvalidPreviewParamException failure) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, failure.getMessage());
        problem.setProperty("code", failure.code());
        return problem;
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ProblemDetail badIdentifier() {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Check the request format and identifiers.");
        problem.setProperty("code", "INVALID_REQUEST");
        return problem;
    }

    @ExceptionHandler(ArtifactAccessException.class)
    ProblemDetail accessFailure(ArtifactAccessException failure) {
        return ArtifactAccessAdvice.toProblem(failure);
    }

    @ExceptionHandler({IOException.class, NoSuchElementException.class})
    ProblemDetail readFailed(Exception failure, HttpServletResponse response) {
        // A pan or layer switch may disconnect while a PNG is being copied to the client.
        // Keep ordinary file read failures (including premature EOF) visible to a connected caller.
        if (response.isCommitted() || response.getContentType() != null
                && DisconnectedClientHelper.isClientDisconnectedException(failure)) return null;
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Unable to read artifact content.");
        problem.setProperty("code", "READ_FAILED");
        return problem;
    }

    static String etagFor(String digest, String variant) {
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
