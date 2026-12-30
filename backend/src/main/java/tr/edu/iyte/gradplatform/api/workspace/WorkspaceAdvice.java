package tr.edu.iyte.gradplatform.api.workspace;

import java.net.InetAddress;
import java.net.UnknownHostException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;

import tr.edu.iyte.gradplatform.workspace.WorkspaceException;
import tr.edu.iyte.gradplatform.execution.AdmissionFailed;
import tr.edu.iyte.gradplatform.execution.SubmissionRejected;
import tr.edu.iyte.gradplatform.workflow.PipelineRevisionService;

@RestControllerAdvice(basePackageClasses = WorkspaceAdvice.class)
class WorkspaceAdvice {
    @ModelAttribute
    void localOnly(HttpServletRequest request, HttpServletResponse response) throws UnknownHostException {
        response.setHeader("Cache-Control", "no-store");
        if (!InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()) {
            throw new WorkspaceException("LOCAL_ONLY", "Workspace access requires a local connection.");
        }
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ProblemDetail invalidRequest() {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Check the request format and identifiers.");
        problem.setProperty("code", "INVALID_REQUEST");
        return problem;
    }

    @ExceptionHandler
    ProblemDetail failed(AdmissionFailed failure) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, failure.getMessage());
        problem.setProperty("code", AdmissionFailed.CODE);
        problem.setProperty("jobId", failure.jobId());
        return problem;
    }

    @ExceptionHandler(java.io.IOException.class)
    ProblemDetail readFailed() {
        return handle(new WorkspaceException("READ_FAILED", "Cannot verify the source file. Retry the request."));
    }

    @ExceptionHandler(PipelineRevisionService.Conflict.class)
    ProblemDetail conflict() {
        return handle(new WorkspaceException("DRAFT_CONFLICT", "The saved revision changed. Restore a version from Activity to update your draft."));
    }

    @ExceptionHandler({PipelineRevisionService.InvalidDefinition.class, SubmissionRejected.class})
    ProblemDetail invalid(RuntimeException failure) {
        var issues = failure instanceof SubmissionRejected rejection ? rejection.issues()
                : ((PipelineRevisionService.InvalidDefinition) failure).issues();
        var problem = handle(new WorkspaceException("INVALID_WORKFLOW", issues.getFirst().message()));
        problem.setProperty("issues", issues);
        return problem;
    }

    @ExceptionHandler
    ProblemDetail handle(WorkspaceException error) {
        var status = switch (error.code) {
            case "NOT_FOUND" -> HttpStatus.NOT_FOUND;
            case "LOCAL_ONLY" -> HttpStatus.FORBIDDEN;
            case "DRAFT_CONFLICT", "REPLAY_CHANGED", "PROJECT_CONFLICT", "REQUEST_REUSED" -> HttpStatus.CONFLICT;
            case "PRODUCT_TOO_LARGE" -> HttpStatus.CONTENT_TOO_LARGE;
            case "UPLOAD_IN_USE", "INSPECTION_BUSY", "NOT_RETRYABLE" -> HttpStatus.CONFLICT;
            case "READ_FAILED", "UNAVAILABLE_WORKFLOW", "STORAGE_UNAVAILABLE" -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
        var problem = ProblemDetail.forStatusAndDetail(status, error.getMessage());
        problem.setProperty("code", error.code);
        return problem;
    }
}
