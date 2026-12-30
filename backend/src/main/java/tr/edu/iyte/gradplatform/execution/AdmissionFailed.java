package tr.edu.iyte.gradplatform.execution;

import java.util.UUID;

public final class AdmissionFailed extends RuntimeException {
    public static final String CODE = FailureCode.EXECUTOR_ADMISSION_FAILED.name();
    static final String MESSAGE = FailureCode.EXECUTOR_ADMISSION_FAILED.message;
    private final UUID jobId;

    AdmissionFailed(UUID jobId, RuntimeException cause) {
        super(MESSAGE, cause);
        this.jobId = jobId;
    }

    public UUID jobId() {
        return jobId;
    }
}
