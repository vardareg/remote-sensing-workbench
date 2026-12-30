package tr.edu.iyte.gradplatform.api.artifact;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import tr.edu.iyte.gradplatform.artifact.ArtifactAccessException;

@RestControllerAdvice
public class ArtifactAccessAdvice {
    @ExceptionHandler(ArtifactAccessException.class)
    ProblemDetail accessFailure(ArtifactAccessException failure) {
        return toProblem(failure);
    }

    public static ProblemDetail toProblem(ArtifactAccessException failure) {
        var status = switch (failure.reason()) {
            case NOT_FOUND, MISSING_PAYLOAD -> HttpStatus.NOT_FOUND;
            case READ_FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
            default -> HttpStatus.CONFLICT;
        };
        return ProblemDetail.forStatusAndDetail(status, failure.reason().name());
    }
}
