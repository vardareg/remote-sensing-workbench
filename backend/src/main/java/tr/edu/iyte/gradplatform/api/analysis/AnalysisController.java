package tr.edu.iyte.gradplatform.api.analysis;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.analysis.InteractiveAnalysisService;
import tr.edu.iyte.gradplatform.plugin.contract.PluginOutputException;
import tr.edu.iyte.gradplatform.plugin.contract.PluginUnavailableException;

@RestController
@RequestMapping("/api/analysis")
class AnalysisController {
    private final InteractiveAnalysisService analysis;

    AnalysisController(InteractiveAnalysisService analysis) {
        this.analysis = analysis;
    }

    record Request(UUID preparedRasterId, JsonNode longitude, JsonNode latitude) {
        Request {
            if (preparedRasterId == null || longitude == null || !longitude.isNumber()
                    || latitude == null || !latitude.isNumber()) {
                throw new IllegalArgumentException("Expected a prepared raster UUID and numeric coordinates");
            }
        }

        @JsonAnySetter
        void rejectUnknownField(String name, Object value) {
            throw new IllegalArgumentException("Unknown analysis field");
        }
    }

    record Created(UUID artifactId, DataType type, String profileUrl) {}

    @PostMapping(path = "/spectral-profile", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Created> spectralProfile(@RequestBody Request request) throws IOException {
        var result = analysis.spectralProfile(new ArtifactId(request.preparedRasterId()),
                request.longitude().asDouble(), request.latitude().asDouble());
        var id = result.artifactId().value();
        var url = "/api/artifacts/" + id + "/profile";
        return ResponseEntity.created(URI.create(url)).body(new Created(id, result.type(), url));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformed() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "MALFORMED_PROFILE_REQUEST");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalidCoordinate() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_COORDINATE");
    }

    @ExceptionHandler(PluginUnavailableException.class)
    ProblemDetail unavailable() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "PROFILE_UNAVAILABLE");
    }

    @ExceptionHandler(PluginOutputException.class)
    ProblemDetail invalidOutput() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "INVALID_PROFILE_OUTPUT");
    }
}
