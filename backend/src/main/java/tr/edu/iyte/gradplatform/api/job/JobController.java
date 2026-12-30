package tr.edu.iyte.gradplatform.api.job;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.execution.AdmissionFailed;
import tr.edu.iyte.gradplatform.execution.JobDetails;
import tr.edu.iyte.gradplatform.execution.JobPollingRepository;
import tr.edu.iyte.gradplatform.execution.JobSubmissionService;
import tr.edu.iyte.gradplatform.execution.SubmissionRejected;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition.RevisionDeserializer;
import tr.edu.iyte.gradplatform.workflow.WorkflowValidator;
import tr.edu.iyte.gradplatform.workflow.WorkflowValidator.Issue;

@RestController
@RequestMapping("/api/jobs")
class JobController {
    private final JobSubmissionService submissions;

    private final JobPollingRepository jobs;

    JobController(JobSubmissionService submissions, JobPollingRepository jobs) {
        this.submissions = submissions;
        this.jobs = jobs;
    }

    @GetMapping("/{id}")
    ResponseEntity<JobDetails> details(@PathVariable UUID id) {
        return jobs.find(id).map(job -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(job))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    // Numeric pipeline IDs and provider names such as "true" are legal strings.
    // Do not turn other JSON scalar types into those identifiers.
    static final class IdentifierDeserializer extends ValueDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(String.class, "Expected a string identifier");
            }
            return parser.getString();
        }
    }

    record Request(@JsonDeserialize(using = IdentifierDeserializer.class) String pipelineId,
                   @JsonDeserialize(using = RevisionDeserializer.class) long revision,
                   Map<String, UUID> inputs,
                   @JsonDeserialize(using = IdentifierDeserializer.class) String provider) {
        Request {
            if (!WorkflowValidator.validPipelineId(pipelineId) || revision < 1 || inputs == null) {
                throw new IllegalArgumentException("Expected pipeline ID, positive revision and input map");
            }
            inputs = Map.copyOf(inputs);
        }

        @JsonAnySetter
        void rejectUnknownField(String name, Object value) {
            throw new IllegalArgumentException("Unknown submission field");
        }
    }

    record Accepted(UUID jobId) {}
    record AdmissionError(UUID jobId, String code, String message) {}
    record Rejection(boolean valid, List<Issue> issues) {}

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Accepted submit(@RequestBody Request request) throws IOException {
        var inputs = new HashMap<String, ArtifactId>();
        request.inputs().forEach((name, id) -> inputs.put(name, new ArtifactId(id)));
        Optional<PluginId> provider;
        try {
            provider = Optional.ofNullable(request.provider()).map(PluginId::new);
        } catch (IllegalArgumentException invalid) {
            throw new InvalidProviderId();
        }
        return new Accepted(submissions.submit(request.pipelineId(), request.revision(), inputs, provider));
    }

    private static final class InvalidProviderId extends RuntimeException {}

    @ExceptionHandler({HttpMessageNotReadableException.class, InvalidProviderId.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Rejection malformed() {
        return new Rejection(false, List.of(new Issue("MALFORMED_SUBMISSION", "body",
                "Expected a pipeline ID, positive integer revision, named artifact UUIDs and optional provider ID")));
    }

    @ExceptionHandler(AdmissionFailed.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    AdmissionError admissionFailed(AdmissionFailed failure) {
        return new AdmissionError(failure.jobId(), AdmissionFailed.CODE, failure.getMessage());
    }

    @ExceptionHandler(SubmissionRejected.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_CONTENT)
    Rejection rejected(SubmissionRejected failure) {
        return new Rejection(false, failure.issues());
    }
}
